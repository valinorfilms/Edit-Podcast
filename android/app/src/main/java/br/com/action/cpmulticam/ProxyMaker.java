package br.com.action.cpmulticam;

import android.content.Context;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import com.arthenica.ffmpegkit.FFmpegKit;
import com.arthenica.ffmpegkit.FFmpegKitConfig;
import com.arthenica.ffmpegkit.FFmpegSession;
import com.arthenica.ffmpegkit.FFprobeKit;
import com.arthenica.ffmpegkit.MediaInformation;
import com.arthenica.ffmpegkit.MediaInformationSession;
import com.arthenica.ffmpegkit.ReturnCode;
import com.arthenica.ffmpegkit.StreamInformation;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;

/**
 * Proxy para vídeo que o chip não decodifica (ex.: H.264/H.265 4:2:2 10 bits):
 * o FFmpeg decodifica por software e entrega quadros 1080p 4:2:0 por um pipe;
 * o encoder de hardware do aparelho (MediaCodec) grava em H.264 com os mesmos tempos do original.
 */
final class ProxyMaker {
  interface Listener { void progress(int pct, double fps, long etaSec); }

  private volatile boolean canceled = false;
  private volatile long sessionId = -1;

  void cancel() {
    canceled = true;
    if (sessionId >= 0) try { FFmpegKit.cancel(sessionId); } catch (Exception ignored) {}
  }

  /** Cria o proxy e devolve o arquivo. Roda na thread de quem chama (use uma thread própria). */
  File make(Context ctx, Uri src, File out, Listener l) throws Exception {
    String in = FFmpegKitConfig.getSafParameterForRead(ctx, src);
    MediaInformationSession info = FFprobeKit.getMediaInformation(in);
    MediaInformation mi = info.getMediaInformation();
    if (mi == null) throw new Exception("não consegui ler o vídeo");
    StreamInformation vs = null;
    for (StreamInformation s : mi.getStreams()) if ("video".equals(s.getType())) { vs = s; break; }
    if (vs == null) throw new Exception("o arquivo não tem vídeo");
    long sw = vs.getWidth() != null ? vs.getWidth() : 3840, sh = vs.getHeight() != null ? vs.getHeight() : 2160;
    int H = (int) Math.min(1080, sh);
    int W = (int) (Math.round(H * (double) sw / sh / 2.0) * 2);
    double fps = rate(vs.getRealFrameRate());
    if (fps <= 0) fps = rate(vs.getAverageFrameRate());
    if (fps <= 0) fps = 30;
    double durS = 0;
    try { durS = Double.parseDouble(mi.getDuration()); } catch (Exception ignored) {}
    long totalFrames = durS > 0 ? Math.round(durS * fps) : 0;

    // encoder H.264 de hardware
    MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, W, H);
    fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
    fmt.setInteger(MediaFormat.KEY_BIT_RATE, W * H >= 1920 * 1080 ? 16_000_000 : 10_000_000);
    fmt.setInteger(MediaFormat.KEY_FRAME_RATE, (int) Math.round(fps));
    fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
    MediaCodec enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
    enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
    enc.start();
    File tmp = new File(out.getPath() + ".part");
    MediaMuxer mux = new MediaMuxer(tmp.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
    boolean muxing = false;

    String pipe = FFmpegKitConfig.registerNewFFmpegPipe(ctx);
    String[] args = {"-y", "-hide_banner", "-loglevel", "error", "-threads", "0", "-i", in, "-map", "0:v:0", "-an", "-sn", "-dn",
        "-vf", "scale=" + W + ":" + H + ":flags=bilinear,format=yuv420p", "-vsync", "passthrough", "-f", "rawvideo", "-pix_fmt", "yuv420p", pipe};
    final Exception[] ffErr = {null};
    FFmpegSession ses = FFmpegKit.executeWithArgumentsAsync(args, s -> {
      if (!ReturnCode.isSuccess(s.getReturnCode()) && !ReturnCode.isCancel(s.getReturnCode()))
        ffErr[0] = new Exception("FFmpeg: " + String.valueOf(s.getFailStackTrace() != null ? s.getFailStackTrace() : s.getOutput()));
    });
    sessionId = ses.getSessionId();

    int frameSize = W * H * 3 / 2;
    byte[] frame = new byte[frameSize];
    MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
    long n = 0, t0 = System.currentTimeMillis();
    int lastPct = -1;
    try (InputStream pin = new FileInputStream(pipe)) {
      boolean eos = false;
      while (!eos) {
        if (canceled) throw new Exception("cancelado");
        // lê um quadro inteiro do pipe
        int got = 0;
        while (got < frameSize) { int r = pin.read(frame, got, frameSize - got); if (r < 0) break; got += r; }
        boolean last = got < frameSize;
        int ix;
        while ((ix = enc.dequeueInputBuffer(20_000)) < 0) {
          muxing = drain(enc, mux, bi, muxing, false);
          if (canceled) throw new Exception("cancelado");
        }
        long pts = Math.round(n * 1_000_000.0 / fps);
        if (last) {
          enc.queueInputBuffer(ix, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
          eos = true;
        } else {
          Image img = enc.getInputImage(ix);
          fill(img, frame, W, H);
          enc.queueInputBuffer(ix, 0, frameSize, pts, 0);
          n++;
        }
        muxing = drain(enc, mux, bi, muxing, false);
        if (totalFrames > 0) {
          int pct = (int) Math.min(99, n * 100 / totalFrames);
          if (pct != lastPct) { lastPct = pct; double sec = (System.currentTimeMillis() - t0) / 1000.0, f = sec > 0 ? n / sec : 0; l.progress(pct, f, f > 0 ? Math.round((totalFrames - n) / f) : -1); }
        }
      }
      drain(enc, mux, bi, muxing, true);
    } finally {
      try { enc.stop(); } catch (Exception ignored) {}
      enc.release();
      try { if (trackHolder[0] >= 0) mux.stop(); } catch (Exception ignored) {}
      mux.release();
      try { FFmpegKitConfig.closeFFmpegPipe(pipe); } catch (Exception ignored) {}
    }
    if (canceled) { tmp.delete(); throw new Exception("cancelado"); }
    if (ffErr[0] != null && n == 0) { tmp.delete(); throw ffErr[0]; }
    if (n == 0) { tmp.delete(); throw new Exception("nenhum quadro decodificado"); }
    if (!tmp.renameTo(out)) throw new Exception("não consegui salvar o proxy");
    l.progress(100, 0, 0);
    return out;
  }

  private final int[] trackHolder = {-1};

  /** Tira os quadros prontos do encoder e grava no MP4. Devolve true quando o muxer já começou. */
  private boolean drain(MediaCodec enc, MediaMuxer mux, MediaCodec.BufferInfo bi, boolean started, boolean untilEos) {
    while (true) {
      int ox = enc.dequeueOutputBuffer(bi, untilEos ? 10_000 : 0);
      if (ox == MediaCodec.INFO_TRY_AGAIN_LATER) { if (!untilEos) return started; continue; }
      if (ox == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
        if (!started) { trackHolder[0] = mux.addTrack(enc.getOutputFormat()); mux.start(); started = true; }
        continue;
      }
      if (ox < 0) continue;
      ByteBuffer ob = enc.getOutputBuffer(ox);
      if ((bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) bi.size = 0;
      if (bi.size > 0 && started && ob != null) {
        ob.position(bi.offset);
        ob.limit(bi.offset + bi.size);
        mux.writeSampleData(trackHolder[0], ob, bi);
      }
      enc.releaseOutputBuffer(ox, false);
      if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return started;
    }
  }

  /** Copia um quadro I420 (Y, U, V) para a imagem de entrada do encoder, respeitando os strides. */
  private static void fill(Image img, byte[] f, int W, int H) {
    Image.Plane[] p = img.getPlanes();
    int[] off = {0, W * H, W * H + (W / 2) * (H / 2)};
    for (int k = 0; k < 3; k++) {
      int w = k == 0 ? W : W / 2, h = k == 0 ? H : H / 2;
      ByteBuffer b = p[k].getBuffer();
      int rs = p[k].getRowStride(), ps = p[k].getPixelStride();
      for (int y = 0; y < h; y++) {
        int src = off[k] + y * w;
        if (ps == 1) {
          b.position(y * rs);
          b.put(f, src, w);
        } else {
          int base = y * rs;
          for (int x = 0; x < w; x++) b.put(base + x * ps, f[src + x]);
        }
      }
    }
  }

  private static double rate(String r) {
    if (r == null || r.isEmpty()) return 0;
    try {
      int k = r.indexOf('/');
      if (k > 0) { double a = Double.parseDouble(r.substring(0, k)), b = Double.parseDouble(r.substring(k + 1)); return b > 0 ? a / b : 0; }
      return Double.parseDouble(r);
    } catch (Exception e) { return 0; }
  }
}
