package br.com.action.cpmulticam;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.SecureRandom;
import java.util.Locale;

/**
 * Servidor HTTP mínimo só no próprio aparelho (127.0.0.1), com Range de verdade (posiciona no arquivo).
 * O vídeo e os áudios do projeto tocam e são lidos direto do original escolhido pelo usuário.
 * Um token aleatório por sessão impede que outros apps leiam os arquivos.
 */
final class LocalMediaHttp {
  private static LocalMediaHttp inst;
  private final Context ctx;
  private final ServerSocket ss;
  final String token;

  static synchronized LocalMediaHttp get(Context ctx) throws Exception {
    if (inst == null) inst = new LocalMediaHttp(ctx.getApplicationContext());
    return inst;
  }

  private LocalMediaHttp(Context ctx) throws Exception {
    this.ctx = ctx;
    ss = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    byte[] b = new byte[16];
    new SecureRandom().nextBytes(b);
    StringBuilder sb = new StringBuilder();
    for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x));
    token = sb.toString();
    Thread t = new Thread(this::loop, "media-http");
    t.setDaemon(true);
    t.start();
  }

  String base() { return "http://127.0.0.1:" + ss.getLocalPort() + "/" + token; }

  private void loop() {
    while (true) {
      try {
        Socket s = ss.accept();
        Thread t = new Thread(() -> handle(s), "media-req");
        t.setDaemon(true);
        t.start();
      } catch (Exception e) {
        if (ss.isClosed()) return;
      }
    }
  }

  private static void head(OutputStream os, String status, String type, long len, String extra) throws Exception {
    StringBuilder h = new StringBuilder();
    h.append("HTTP/1.1 ").append(status).append("\r\n");
    h.append("Access-Control-Allow-Origin: *\r\n");
    h.append("Access-Control-Allow-Headers: Range, Content-Type\r\n");
    h.append("Access-Control-Expose-Headers: Content-Range, Content-Length, Accept-Ranges\r\n");
    h.append("Access-Control-Allow-Private-Network: true\r\n");
    h.append("Accept-Ranges: bytes\r\n");
    h.append("Cache-Control: no-store\r\n");
    h.append("Connection: close\r\n");
    if (type != null) h.append("Content-Type: ").append(type).append("\r\n");
    if (len >= 0) h.append("Content-Length: ").append(len).append("\r\n");
    if (extra != null) h.append(extra);
    h.append("\r\n");
    os.write(h.toString().getBytes("ISO-8859-1"));
  }

  private void handle(Socket s) {
    try (Socket sock = s) {
      sock.setSoTimeout(30000);
      BufferedReader rd = new BufferedReader(new InputStreamReader(sock.getInputStream(), "ISO-8859-1"));
      String line = rd.readLine();
      if (line == null) return;
      String[] p = line.split(" ");
      String method = p[0], target = p.length > 1 ? p[1] : "/";
      String range = null;
      for (String l; (l = rd.readLine()) != null && !l.isEmpty(); ) {
        int k = l.indexOf(':');
        if (k > 0 && l.substring(0, k).trim().equalsIgnoreCase("range")) range = l.substring(k + 1).trim();
      }
      OutputStream os = sock.getOutputStream();
      if ("OPTIONS".equals(method)) { head(os, "204 No Content", null, 0, "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n"); os.flush(); return; }
      int q = target.indexOf('?');
      String path = q >= 0 ? target.substring(0, q) : target;
      String u = null;
      if (q >= 0) for (String kv : target.substring(q + 1).split("&")) if (kv.startsWith("u=")) u = URLDecoder.decode(kv.substring(2), "UTF-8");
      if (!path.equals("/" + token + "/m") || u == null) { head(os, "404 Not Found", "text/plain", 0, null); os.flush(); return; }

      ContentResolver cr = ctx.getContentResolver();
      Uri src = Uri.parse(u);
      try (ParcelFileDescriptor pfd = cr.openFileDescriptor(src, "r");
           FileInputStream in = new FileInputStream(pfd.getFileDescriptor())) {
        FileChannel ch = in.getChannel();
        long len = pfd.getStatSize();
        if (len < 0) { try { len = ch.size(); } catch (Exception e) { len = MediaServer.size(cr, src); } }
        String mime = cr.getType(src);
        if (mime == null || mime.equals("video/quicktime")) mime = "video/mp4";
        long start = 0, end = len - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=") && len > 0) {
          String[] r = range.substring(6).split(",")[0].trim().split("-", -1);
          if (!r[0].isEmpty()) { start = Long.parseLong(r[0]); if (r.length > 1 && !r[1].isEmpty()) end = Math.min(len - 1, Long.parseLong(r[1])); }
          else if (r.length > 1 && !r[1].isEmpty()) start = Math.max(0, len - Long.parseLong(r[1]));
          if (start >= len) { head(os, "416 Range Not Satisfiable", null, 0, "Content-Range: bytes */" + len + "\r\n"); os.flush(); return; }
          partial = true;
        }
        long count = end - start + 1;
        if (partial) head(os, "206 Partial Content", mime, count, "Content-Range: bytes " + start + "-" + end + "/" + len + "\r\n");
        else head(os, "200 OK", mime, len, null);
        if ("HEAD".equals(method)) { os.flush(); return; }
        ch.position(start);
        ByteBuffer buf = ByteBuffer.allocate(256 * 1024);
        long left = count;
        while (left > 0) {
          buf.clear();
          if (left < buf.capacity()) buf.limit((int) left);
          int n = ch.read(buf);
          if (n <= 0) break;
          os.write(buf.array(), 0, n);
          left -= n;
        }
        os.flush();
      } catch (java.io.FileNotFoundException | SecurityException e) {
        head(os, "404 Not Found", "text/plain", 0, null);
        os.flush();
      }
    } catch (Exception ignored) {
      // conexão encerrada pelo player (normal ao pular na linha do tempo)
    }
  }
}
