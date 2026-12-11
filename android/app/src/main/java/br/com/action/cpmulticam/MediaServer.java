package br.com.action.cpmulticam;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Serve os arquivos escolhidos (content://, com permissão guardada) para o WebView em
 * https://localhost/_media/?u=<uri>, com suporte a Range. Assim a prévia toca e o app lê
 * os áudios direto do arquivo original, sem copiar e sem precisar escolher de novo.
 */
final class MediaServer {
  static final String PATH = "/_media/";

  static boolean handles(WebResourceRequest req) {
    Uri u = req.getUrl();
    return u != null && u.getPath() != null && u.getPath().startsWith(PATH) && u.getQueryParameter("u") != null;
  }

  static WebResourceResponse serve(Context ctx, WebResourceRequest req) {
    Map<String, String> h = new HashMap<>();
    h.put("Access-Control-Allow-Origin", "*");
    h.put("Accept-Ranges", "bytes");
    h.put("Cache-Control", "no-store");
    try {
      ContentResolver cr = ctx.getContentResolver();
      Uri src = Uri.parse(req.getUrl().getQueryParameter("u"));
      AssetFileDescriptor afd = cr.openAssetFileDescriptor(src, "r");
      if (afd == null) throw new IOException("sem acesso");
      long len = afd.getLength();
      if (len < 0) len = size(cr, src);
      String mime = cr.getType(src);
      String low = src.toString().toLowerCase(java.util.Locale.ROOT);
      if (mime == null || mime.equals("video/quicktime") || low.endsWith(".mov")) mime = mime != null && mime.startsWith("audio/") ? mime : "video/mp4";
      long start = 0, end = len - 1;
      int status = 200;
      String range = null;
      Map<String, String> rq = req.getRequestHeaders();
      if (rq != null) for (Map.Entry<String, String> e : rq.entrySet()) if ("range".equalsIgnoreCase(e.getKey())) range = e.getValue();
      if (range != null && range.startsWith("bytes=") && len > 0) {
        String[] p = range.substring(6).split(",")[0].trim().split("-", -1);
        if (!p[0].isEmpty()) {
          start = Long.parseLong(p[0]);
          if (p.length > 1 && !p[1].isEmpty()) end = Math.min(len - 1, Long.parseLong(p[1]));
        } else if (p.length > 1 && !p[1].isEmpty()) {   // bytes=-N (últimos N)
          start = Math.max(0, len - Long.parseLong(p[1]));
        }
        if (start >= len) {
          afd.close();
          h.put("Content-Range", "bytes */" + len);
          return new WebResourceResponse(mime, null, 416, "Range Not Satisfiable", h, new java.io.ByteArrayInputStream(new byte[0]));
        }
        status = 206;
        h.put("Content-Range", "bytes " + start + "-" + end + "/" + len);
      }
      FileInputStream in = afd.createInputStream();
      long count = len >= 0 ? end - start + 1 : -1;
      if (count >= 0) h.put("Content-Length", String.valueOf(count));
      // O WebView do Android aplica o Range sozinho (pula os bytes iniciais do stream que devolvemos).
      // s=0 (padrão): devolve desde o byte 0 até o fim pedido e deixa o WebView pular.
      // s=1: nós mesmos pulamos (para versões do WebView que não pulam). O app testa qual funciona.
      boolean selfSkip = "1".equals(req.getUrl().getQueryParameter("s"));
      InputStream body;
      if (selfSkip) {
        long skip = start;
        while (skip > 0) { long n = in.skip(skip); if (n <= 0) break; skip -= n; }
        body = count >= 0 ? new Limited(in, count) : in;
      } else {
        body = len >= 0 ? new Limited(in, end + 1) : in;
      }
      return new WebResourceResponse(mime, null, status, status == 206 ? "Partial Content" : "OK", h, body);
    } catch (Exception e) {
      return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", h, new java.io.ByteArrayInputStream(String.valueOf(e.getMessage()).getBytes()));
    }
  }

  static long size(ContentResolver cr, Uri u) {
    try (Cursor c = cr.query(u, new String[] {OpenableColumns.SIZE}, null, null, null)) {
      if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
    } catch (Exception ignored) {}
    return -1;
  }

  /** Lê no máximo N bytes e fecha o arquivo no fim. */
  private static final class Limited extends InputStream {
    private final InputStream in;
    private long left;
    Limited(InputStream in, long n) { this.in = in; this.left = n; }
    @Override public int read() throws IOException { if (left <= 0) return -1; int b = in.read(); if (b >= 0) left--; return b; }
    @Override public int read(byte[] b, int off, int len) throws IOException {
      if (left <= 0) return -1;
      int n = in.read(b, off, (int) Math.min(len, left));
      if (n > 0) left -= n;
      return n;
    }
    @Override public int available() throws IOException { return (int) Math.min(Integer.MAX_VALUE, Math.min(left, in.available())); }
    @Override public void close() throws IOException { in.close(); }
  }
}
