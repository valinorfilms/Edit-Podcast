package br.com.action.cpmulticam;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.view.WindowManager;
import androidx.activity.result.ActivityResult;
import androidx.media3.common.Effect;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.ChannelMixingAudioProcessor;
import androidx.media3.common.audio.ChannelMixingMatrix;
import androidx.media3.effect.BitmapOverlay;
import androidx.media3.effect.OverlayEffect;
import androidx.media3.common.OverlaySettings;
import androidx.media3.effect.Presentation;
import androidx.media3.effect.SingleColorLut;
import androidx.media3.effect.StaticOverlaySettings;
import androidx.media3.transformer.AudioEncoderSettings;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.DefaultEncoderFactory;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.EditedMediaItemSequence;
import androidx.media3.transformer.Effects;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.ProgressHolder;
import androidx.media3.transformer.Transformer;
import androidx.media3.transformer.VideoEncoderSettings;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.google.common.collect.ImmutableList;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Render do episódio no próprio aparelho com o Media3 Transformer:
 * vinheta → cortes das câmeras (com LUT) → encerramento, áudio dos microfones com ganho,
 * lower thirds por cima, MP4 H.264 + AAC.
 */
@CapacitorPlugin(name = "Render")
public class RenderPlugin extends Plugin {

  private Transformer transformer;
  private final Handler main = new Handler(Looper.getMainLooper());
  private Runnable poll;
  private String outPath;

  // ---------- escolher os arquivos originais (guarda a permissão para sempre) ----------
  @PluginMethod
  public void pickMedia(PluginCall call) {
    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
    i.addCategory(Intent.CATEGORY_OPENABLE);
    i.setType("*/*");
    i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {"video/*", "audio/*"});
    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
    startActivityForResult(call, i, "onPicked");
  }

  @ActivityCallback
  private void onPicked(PluginCall call, ActivityResult result) {
    if (call == null) return;
    if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) {
      call.reject("cancelado");
      return;
    }
    Intent d = result.getData();
    List<Uri> uris = new ArrayList<>();
    if (d.getClipData() != null) {
      for (int k = 0; k < d.getClipData().getItemCount(); k++) uris.add(d.getClipData().getItemAt(k).getUri());
    } else if (d.getData() != null) uris.add(d.getData());
    ContentResolver cr = getContext().getContentResolver();
    JSArray arr = new JSArray();
    for (Uri u : uris) {
      try { cr.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) {}
      String name = u.getLastPathSegment();
      try (Cursor c = cr.query(u, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
        if (c != null && c.moveToFirst()) name = c.getString(0);
      } catch (Exception ignored) {}
      JSObject o = new JSObject();
      o.put("uri", u.toString());
      o.put("name", name);
      arr.put(o);
    }
    JSObject ret = new JSObject();
    ret.put("files", arr);
    call.resolve(ret);
  }

  // ---------- render ----------
  @PluginMethod
  public void render(PluginCall call) {
    if (transformer != null) { call.reject("Já existe um render em andamento."); return; }
    final JSONObject job = call.getData();
    main.post(() -> {
      try {
        start(job);
        JSObject ret = new JSObject();
        ret.put("path", outPath);
        call.resolve(ret);
      } catch (Exception e) {
        transformer = null;
        call.reject("Não consegui montar o render: " + e.getMessage());
      }
    });
  }

  @PluginMethod
  public void cancel(PluginCall call) {
    main.post(() -> {
      if (transformer != null) transformer.cancel();
      stopPoll();
      transformer = null;
      call.resolve();
    });
  }

  private void start(JSONObject job) throws Exception {
    Context ctx = getContext();
    final boolean audioOnly = job.optBoolean("audioOnly", false);
    int W = job.optInt("width", 1920), H = job.optInt("height", 1080);
    int bitrate = job.optInt("bitrate", 25_000_000);
    long introUs = job.optLong("introUs", 0);
    String name = job.optString("name", "Multicam.mp4");

    Presentation pres = Presentation.createForWidthAndHeight(W, H, Presentation.LAYOUT_SCALE_TO_FIT);
    SingleColorLut lut = job.optBoolean("lut", false) ? loadLut(ctx, job.optString("lutAsset", "cp/lut33.bin")) : null;

    List<EditedMediaItemSequence> seqs = new ArrayList<>();

    // vídeo: vinheta, cortes, encerramento
    if (!audioOnly) {
      List<EditedMediaItem> video = new ArrayList<>();
      String intro = job.optString("introVideo", "");
      if (!intro.isEmpty()) video.add(videoItem(Uri.parse(intro), -1, -1, ImmutableList.of(pres)));
      JSONArray clips = job.getJSONArray("clips");
      for (int i = 0; i < clips.length(); i++) {
        JSONObject c = clips.getJSONObject(i);
        List<Effect> fx = new ArrayList<>();
        if (lut != null) fx.add(lut);
        fx.add(pres);
        video.add(videoItem(Uri.parse(c.getString("uri")), c.getLong("startUs"), c.getLong("endUs"), fx));
      }
      String outro = job.optString("outroVideo", "");
      if (!outro.isEmpty()) video.add(videoItem(Uri.parse(outro), -1, -1, ImmutableList.of(pres)));
      seqs.add(EditedMediaItemSequence.withVideoFrom(video));
    }

    // áudio da vinheta (8 s, passa por baixo do começo da conversa)
    String introAudio = job.optString("introAudio", "");
    if (!introAudio.isEmpty()) {
      seqs.add(EditedMediaItemSequence.withAudioFrom(ImmutableList.of(audioItem(Uri.parse(introAudio), -1, -1, 0f, -1))));
    }

    // microfones: silêncio da vinheta + trecho da conversa (+ encerramento na 1ª faixa)
    JSONArray audios = job.getJSONArray("audios");
    Uri silence = introUs > 0 ? Uri.fromFile(silenceWav(ctx, introUs)) : null;
    for (int i = 0; i < audios.length(); i++) {
      JSONObject a = audios.getJSONObject(i);
      List<EditedMediaItem> items = new ArrayList<>();
      if (silence != null) items.add(audioItem(silence, -1, -1, 0f, -1));
      items.add(audioItem(Uri.parse(a.getString("uri")), a.getLong("startUs"), a.getLong("endUs"), (float) a.optDouble("gainDb", 0), a.optInt("sel", -1)));
      if (i == 0 && !job.optString("outroAudio", "").isEmpty()) {
        items.add(audioItem(Uri.parse(job.getString("outroAudio")), -1, -1, 0f, -1));
      }
      seqs.add(EditedMediaItemSequence.withAudioFrom(items));
    }

    Composition.Builder cb = new Composition.Builder(seqs);
    List<androidx.media3.effect.TextureOverlay> overlays = new ArrayList<>();
    JSONArray ov = job.optJSONArray("overlays");
    if (!audioOnly && ov != null && ov.length() > 0) overlays.add(new LowerThirds(ov, W, H));
    JSONObject tail = job.optJSONObject("tail");
    if (!audioOnly && tail != null) {
      overlays.add(new FrameSequence(ctx, tail.getString("dir"), tail.getInt("count"), tail.getDouble("fps"), tail.getLong("startUs"), W, H));
    }
    if (!overlays.isEmpty()) {
      cb.setEffects(new Effects(ImmutableList.of(), ImmutableList.of(new OverlayEffect(ImmutableList.copyOf(overlays)))));
    }
    Composition composition = cb.build();

    File out = outFile(ctx, name);
    outPath = out.getAbsolutePath();

    DefaultEncoderFactory enc = new DefaultEncoderFactory.Builder(ctx)
        .setRequestedVideoEncoderSettings(new VideoEncoderSettings.Builder().setBitrate(bitrate).build())
        .setRequestedAudioEncoderSettings(new AudioEncoderSettings.Builder().setBitrate(320_000).build())
        .build();
    transformer = new Transformer.Builder(ctx)
        .setVideoMimeType(MimeTypes.VIDEO_H264)
        .setAudioMimeType(MimeTypes.AUDIO_AAC)
        .setEncoderFactory(enc)
        .addListener(new Transformer.Listener() {
          @Override
          public void onCompleted(Composition c, ExportResult r) {
            stopPoll();
            transformer = null;
            MediaScannerConnection.scanFile(getContext(), new String[] {outPath}, null, null);
            JSObject o = new JSObject();
            o.put("path", outPath);
            o.put("sizeBytes", new File(outPath).length());
            notifyListeners("done", o);
          }

          @Override
          public void onError(Composition c, ExportResult r, ExportException e) {
            stopPoll();
            transformer = null;
            JSObject o = new JSObject();
            o.put("message", e.getMessage() + (e.getCause() != null ? " — " + e.getCause().getMessage() : "") + " [" + e.getErrorCodeName() + "]");
            notifyListeners("error", o);
          }
        })
        .build();
    transformer.start(composition, outPath);
    keepScreen(true);
    startPoll();
  }

  private EditedMediaItem videoItem(Uri uri, long startUs, long endUs, List<Effect> fx) {
    MediaItem.Builder mb = new MediaItem.Builder().setUri(uri);
    if (startUs >= 0) {
      mb.setClippingConfiguration(new MediaItem.ClippingConfiguration.Builder().setStartPositionUs(startUs).setEndPositionUs(endUs).build());
    }
    return new EditedMediaItem.Builder(mb.build())
        .setRemoveAudio(true)
        .setEffects(new Effects(ImmutableList.of(), fx))
        .build();
  }

  /** Item de áudio convertido para estéreo, com ganho e, se sel >= 0, só um canal (lapela L/R). */
  private EditedMediaItem audioItem(Uri uri, long startUs, long endUs, float gainDb, int sel) {
    MediaItem.Builder mb = new MediaItem.Builder().setUri(uri);
    if (startUs >= 0) {
      mb.setClippingConfiguration(new MediaItem.ClippingConfiguration.Builder().setStartPositionUs(startUs).setEndPositionUs(endUs).build());
    }
    float g = (float) Math.pow(10, gainDb / 20.0);
    ChannelMixingAudioProcessor mix = new ChannelMixingAudioProcessor();
    mix.putChannelMixingMatrix(new ChannelMixingMatrix(1, 2, new float[] {g, g}));
    if (sel == 0) mix.putChannelMixingMatrix(new ChannelMixingMatrix(2, 2, new float[] {g, g, 0f, 0f}));
    else if (sel == 1) mix.putChannelMixingMatrix(new ChannelMixingMatrix(2, 2, new float[] {0f, 0f, g, g}));
    else mix.putChannelMixingMatrix(new ChannelMixingMatrix(2, 2, new float[] {g, 0f, 0f, g}));
    return new EditedMediaItem.Builder(mb.build())
        .setRemoveVideo(true)
        .setEffects(new Effects(ImmutableList.<AudioProcessor>of(mix), ImmutableList.of()))
        .build();
  }

  /** LUT 33³ já ajustado para a faixa legal (r mais externo, depois g, depois b; 3 bytes RGB). */
  private SingleColorLut loadLut(Context ctx, String asset) throws Exception {
    byte[] buf;
    try (InputStream in = ctx.getAssets().open(asset)) {
      buf = new byte[in.available()];
      int off = 0, n;
      while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
    }
    int N = 33;
    int[][][] cube = new int[N][N][N];
    int p = 0;
    for (int r = 0; r < N; r++)
      for (int g = 0; g < N; g++)
        for (int b = 0; b < N; b++) {
          int R = buf[p++] & 255, G = buf[p++] & 255, B = buf[p++] & 255;
          cube[r][g][b] = 0xFF000000 | (R << 16) | (G << 8) | B;
        }
    return SingleColorLut.createFromCube(cube);
  }

  private File silenceWav(Context ctx, long durUs) throws Exception {
    File f = new File(ctx.getCacheDir(), "silencio_" + durUs + ".wav");
    if (f.exists()) return f;
    int sr = 48000, ch = 2;
    long frames = durUs * sr / 1_000_000L;
    long data = frames * ch * 2;
    try (RandomAccessFile w = new RandomAccessFile(f, "rw")) {
      w.setLength(0);
      w.writeBytes("RIFF"); w.writeInt(Integer.reverseBytes((int) (36 + data))); w.writeBytes("WAVE");
      w.writeBytes("fmt "); w.writeInt(Integer.reverseBytes(16)); w.writeShort(Short.reverseBytes((short) 1));
      w.writeShort(Short.reverseBytes((short) ch)); w.writeInt(Integer.reverseBytes(sr));
      w.writeInt(Integer.reverseBytes(sr * ch * 2)); w.writeShort(Short.reverseBytes((short) (ch * 2)));
      w.writeShort(Short.reverseBytes((short) 16));
      w.writeBytes("data"); w.writeInt(Integer.reverseBytes((int) data));
      w.setLength(44 + data);
    }
    return f;
  }

  /** Salva em Filmes/Multicam; se o aparelho não deixar, na pasta do app. */
  private File outFile(Context ctx, String name) {
    try {
      File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Multicam");
      if (dir.exists() || dir.mkdirs()) {
        File f = new File(dir, name);
        try (FileOutputStream t = new FileOutputStream(f)) { /* testa se pode gravar */ }
        return f;
      }
    } catch (Exception ignored) {}
    File dir = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
    if (dir != null) { dir.mkdirs(); return new File(dir, name); }
    return new File(ctx.getFilesDir(), name);
  }

  private void startPoll() {
    final ProgressHolder ph = new ProgressHolder();
    poll = new Runnable() {
      @Override
      public void run() {
        if (transformer == null) return;
        int st = transformer.getProgress(ph);
        JSObject o = new JSObject();
        o.put("progress", st == Transformer.PROGRESS_STATE_AVAILABLE ? ph.progress : -1);
        notifyListeners("progress", o);
        main.postDelayed(this, 700);
      }
    };
    main.post(poll);
  }

  private void stopPoll() {
    if (poll != null) main.removeCallbacks(poll);
    poll = null;
    keepScreen(false);
  }

  /** Mantém a tela acesa durante o render, para o Android não pausar o app. */
  private void keepScreen(boolean on) {
    Activity a = getActivity();
    if (a == null) return;
    a.runOnUiThread(() -> {
      if (on) a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
      else a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    });
  }

  /** Final da vinheta com transparência (quadros WebP dos assets) por cima do começo da conversa. */
  private static final class FrameSequence extends BitmapOverlay {
    private final Context ctx;
    private final String dir;
    private final int count, W, H;
    private final double fps;
    private final long startUs;
    private final Bitmap empty;
    private int cur = -1;
    private Bitmap curBm;

    FrameSequence(Context ctx, String dir, int count, double fps, long startUs, int W, int H) {
      this.ctx = ctx; this.dir = dir; this.count = count; this.fps = fps; this.startUs = startUs; this.W = W; this.H = H;
      empty = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
    }

    @Override
    public Bitmap getBitmap(long t) {
      if (t < startUs) return empty;
      int i = (int) Math.floor((t - startUs) / 1e6 * fps + 1e-6);
      if (i >= count) return empty;
      if (i != cur) {
        try (InputStream in = ctx.getAssets().open(String.format(java.util.Locale.ROOT, "%s/%03d.webp", dir, i))) {
          Bitmap b = BitmapFactory.decodeStream(in);
          curBm = (b.getWidth() == W && b.getHeight() == H) ? b : Bitmap.createScaledBitmap(b, W, H, true);
          cur = i;
        } catch (Exception e) {
          return empty;
        }
      }
      return curBm;
    }
  }

  /** Lower thirds: um PNG do tamanho do quadro por letreiro, com fade de entrada e saída. */
  private static final class LowerThirds extends BitmapOverlay {
    private final long[] st, en;
    private final Bitmap[] bm;
    private final Bitmap empty;
    private static final long FADE = 300_000L;

    LowerThirds(JSONArray ov, int W, int H) throws Exception {
      int n = ov.length();
      st = new long[n]; en = new long[n]; bm = new Bitmap[n];
      for (int i = 0; i < n; i++) {
        JSONObject o = ov.getJSONObject(i);
        st[i] = o.getLong("startUs");
        en[i] = o.getLong("endUs");
        String b64 = o.getString("png");
        int c = b64.indexOf(',');
        byte[] bytes = Base64.decode(c >= 0 ? b64.substring(c + 1) : b64, Base64.DEFAULT);
        Bitmap b = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        bm[i] = (b.getWidth() == W && b.getHeight() == H) ? b : Bitmap.createScaledBitmap(b, W, H, true);
      }
      empty = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
    }

    private int active(long t) {
      for (int i = 0; i < st.length; i++) if (t >= st[i] && t < en[i]) return i;
      return -1;
    }

    @Override
    public Bitmap getBitmap(long t) {
      int i = active(t);
      return i >= 0 ? bm[i] : empty;
    }

    @Override
    public OverlaySettings getOverlaySettings(long t) {
      int i = active(t);
      float a = 1f;
      if (i >= 0) {
        a = Math.min(1f, Math.min((t - st[i]) / (float) FADE, (en[i] - t) / (float) FADE));
        a = Math.max(0f, a);
      }
      return new StaticOverlaySettings.Builder().setAlphaScale(a).build();
    }
  }
}
