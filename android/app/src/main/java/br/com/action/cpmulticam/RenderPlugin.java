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
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.util.Base64;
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
import androidx.media3.effect.MatrixTransformation;
import androidx.media3.effect.Presentation;
import androidx.media3.common.util.Size;
import android.graphics.Matrix;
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
import java.io.FileInputStream;
import java.io.OutputStream;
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
  private String renderName = "";
  private String outTree = null, outLabel = null;

  // ---------- escolher os arquivos originais (guarda a permissão para sempre) ----------
  @PluginMethod
  public void pickMedia(PluginCall call) {
    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
    i.addCategory(Intent.CATEGORY_OPENABLE);
    i.setType("*/*");
    String kind = call.getString("kind", "media");
    String[] mimes = "video".equals(kind) ? new String[] {"video/*"} : "audio".equals(kind) ? new String[] {"audio/*", "video/*"} : new String[] {"video/*", "audio/*"};
    i.putExtra(Intent.EXTRA_MIME_TYPES, mimes);
    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, call.getBoolean("multiple", true));
    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
    startActivityForResult(call, i, "onPicked");
  }

  // ---------- proxies (vídeo que o chip não decodifica, ex.: 4:2:2 10 bits) ----------

  private File proxyFile(String uri, String name) {
    File dir = getContext().getExternalFilesDir("proxies");
    if (dir == null) dir = new File(getContext().getFilesDir(), "proxies");
    dir.mkdirs();
    String base = (name == null ? "video" : name).replaceAll("\\.[^.]+$", "").replaceAll("[^A-Za-z0-9_-]", "_");
    return new File(dir, base + "_" + Integer.toHexString(uri.hashCode()) + "_proxy.mp4");
  }

  private boolean opens(Uri u) {
    try (android.os.ParcelFileDescriptor p = getContext().getContentResolver().openFileDescriptor(u, "r")) { return p != null; }
    catch (Exception e) { return false; }
  }

  /** Procura o proxy gravado pela câmera Sony (M4ROOT/SUB/C0093S03.MP4) ou um proxy já criado pelo app. */
  @PluginMethod
  public void findProxy(PluginCall call) {
    String uri = call.getString("uri", ""), name = call.getString("name", "");
    JSObject ret = new JSObject();
    File made = proxyFile(uri, name);
    if (made.exists() && made.length() > 0) {
      ret.put("uri", Uri.fromFile(made).toString()); ret.put("name", made.getName()); ret.put("kind", "app");
      call.resolve(ret); return;
    }
    try {
      Uri u = Uri.parse(uri);
      String doc = DocumentsContract.getDocumentId(u);
      String base = name.replaceAll("\\.[^.]+$", "");
      int k = doc.lastIndexOf('/');
      String dir = k >= 0 ? doc.substring(0, k) : "";
      java.util.List<String> cands = new ArrayList<>();
      for (String sub : new String[] {"SUB", "Sub", "sub", "PROXY", "Proxy"}) {
        String parent = dir.replaceAll("/CLIP$", "/" + sub);
        for (int i = 1; i <= 4; i++) {
          cands.add(parent + "/" + base + "S0" + i + ".MP4");
          cands.add(dir + "/" + sub + "/" + base + "S0" + i + ".MP4");
        }
      }
      cands.add(dir + "/" + base + "S03.MP4");
      java.util.List<Uri> trees = new ArrayList<>();
      try { if (DocumentsContract.isTreeUri(u)) trees.add(u); } catch (Exception ignored) {}
      for (android.content.UriPermission p : getContext().getContentResolver().getPersistedUriPermissions())
        try { if (DocumentsContract.isTreeUri(p.getUri()) && p.getUri().getAuthority().equals(u.getAuthority())) trees.add(p.getUri()); } catch (Exception ignored) {}
      for (String c : cands) {
        java.util.List<Uri> tries = new ArrayList<>();
        for (Uri t : trees) {
          String td = DocumentsContract.getTreeDocumentId(t);
          if (c.startsWith(td)) tries.add(DocumentsContract.buildDocumentUriUsingTree(t, c));
        }
        tries.add(DocumentsContract.buildDocumentUri(u.getAuthority(), c));
        for (Uri t : tries) if (opens(t)) {
          ret.put("uri", t.toString()); ret.put("name", c.substring(c.lastIndexOf('/') + 1)); ret.put("kind", "camera");
          call.resolve(ret); return;
        }
      }
    } catch (Exception ignored) {}
    call.resolve(ret);
  }

  /** Cria um proxy 1080p H.264 4:2:0 no aparelho, num processo separado (um por vez). */
  private android.content.BroadcastReceiver proxyRx;
  private final java.util.Map<String, Long> proxyBeat = new java.util.concurrent.ConcurrentHashMap<>();
  private Runnable proxyWatch;

  private void ensureProxyRx() {
    if (proxyRx != null) return;
    proxyRx = new android.content.BroadcastReceiver() {
      @Override public void onReceive(Context c, Intent i) {
        String id = i.getStringExtra("id");
        if (id == null) return;
        JSObject o = new JSObject();
        o.put("id", id);
        if (i.hasExtra("error")) { o.put("error", i.getStringExtra("error")); proxyBeat.remove(id); }
        else if (i.getBooleanExtra("done", false)) { o.put("done", true); o.put("uri", i.getStringExtra("uri")); o.put("name", i.getStringExtra("name")); proxyBeat.remove(id); }
        else { o.put("pct", i.getIntExtra("pct", 0)); o.put("fps", i.getDoubleExtra("fps", 0)); o.put("eta", i.getLongExtra("eta", -1)); proxyBeat.put(id, System.currentTimeMillis()); }
        notifyListeners("proxy", o, true);
      }
    };
    android.content.IntentFilter f = new android.content.IntentFilter(ProxyService.ACTION);
    if (android.os.Build.VERSION.SDK_INT >= 33) getContext().registerReceiver(proxyRx, f, Context.RECEIVER_NOT_EXPORTED);
    else getContext().registerReceiver(proxyRx, f);
    // vigia: se o processo do proxy cair (falta de memória, erro nativo), avisa o app
    proxyWatch = new Runnable() {
      @Override public void run() {
        long now = System.currentTimeMillis();
        boolean alive = false;
        android.app.ActivityManager am = (android.app.ActivityManager) getContext().getSystemService(Context.ACTIVITY_SERVICE);
        if (am != null && am.getRunningAppProcesses() != null)
          for (android.app.ActivityManager.RunningAppProcessInfo p : am.getRunningAppProcesses())
            if (p.processName != null && p.processName.endsWith(":proxy")) alive = true;
        for (java.util.Map.Entry<String, Long> e : proxyBeat.entrySet()) {
          if (!alive && now - e.getValue() > 15000) {
            proxyBeat.remove(e.getKey());
            JSObject o = new JSObject();
            o.put("id", e.getKey());
            o.put("error", "o conversor fechou sozinho (provável falta de memória do tablet com esse vídeo)");
            notifyListeners("proxy", o, true);
          }
        }
        main.postDelayed(this, 10000);
      }
    };
    main.postDelayed(proxyWatch, 10000);
  }

  @PluginMethod
  public void makeProxy(PluginCall call) {
    final String uri = call.getString("uri", ""), name = call.getString("name", "");
    final File out = proxyFile(uri, name);
    try {
      ensureProxyRx();
      proxyBeat.put(uri, System.currentTimeMillis());
      Intent i = new Intent(getContext(), ProxyService.class).putExtra("uri", uri).putExtra("name", name).putExtra("out", out.getAbsolutePath());
      androidx.core.content.ContextCompat.startForegroundService(getContext(), i);
      JSObject ack = new JSObject();
      ack.put("id", uri);
      call.resolve(ack);
    } catch (Throwable e) {
      call.reject(e.getClass().getSimpleName() + ": " + e.getMessage());
    }
  }

  @PluginMethod
  public void cancelProxy(PluginCall call) {
    try {
      Intent i = new Intent(getContext(), ProxyService.class).setAction("cancel").putExtra("uri", call.getString("uri", ""));
      androidx.core.content.ContextCompat.startForegroundService(getContext(), i);
    } catch (Throwable ignored) {}
    call.resolve();
  }

  /** Erro que fechou o app na última vez (se houver), para mostrar ao usuário. */
  @PluginMethod
  public void lastCrash(PluginCall call) {
    JSObject r = new JSObject();
    File f = new File(getContext().getFilesDir(), "last_crash.txt");
    if (f.exists()) {
      try { r.put("text", new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8")); } catch (Exception ignored) {}
      f.delete();
    }
    call.resolve(r);
  }

  /** Endereço do servidor local de mídia (127.0.0.1) desta sessão. */
  @PluginMethod
  public void mediaBase(PluginCall call) {
    try {
      JSObject r = new JSObject();
      r.put("base", LocalMediaHttp.get(getContext()).base());
      call.resolve(r);
    } catch (Exception e) { call.reject(String.valueOf(e.getMessage())); }
  }

  /** Diz o que é o vídeo (codec, perfil, resolução) e se o aparelho tem decodificador para ele. */
  @PluginMethod
  public void probeVideo(PluginCall call) {
    String uri = call.getString("uri", "");
    new Thread(() -> {
      android.media.MediaExtractor ex = new android.media.MediaExtractor();
      JSObject ret = new JSObject();
      try {
        ex.setDataSource(getContext(), Uri.parse(uri), null);
        for (int i = 0; i < ex.getTrackCount(); i++) {
          android.media.MediaFormat f = ex.getTrackFormat(i);
          String mime = f.getString(android.media.MediaFormat.KEY_MIME);
          if (mime == null || !mime.startsWith("video/")) continue;
          ret.put("mime", mime);
          ret.put("width", f.containsKey("width") ? f.getInteger("width") : 0);
          ret.put("height", f.containsKey("height") ? f.getInteger("height") : 0);
          int prof = f.containsKey("profile") ? f.getInteger("profile") : -1;
          ret.put("profile", prof);
          // perfil direto do cabeçalho do codec (avcC/hvcC): 122 = H.264 4:2:2, 110 = H.264 10 bits, 4 = H.265 RExt (4:2:2)
          int idc = -1;
          java.nio.ByteBuffer csd = f.containsKey("csd-0") ? f.getByteBuffer("csd-0") : null;
          if (csd != null && csd.limit() > 8) {
            if (mime.contains("avc")) {
              // Annex B: 00 00 00 01 67 <profile_idc>
              for (int k = 0; k + 5 < csd.limit(); k++)
                if (csd.get(k) == 0 && csd.get(k + 1) == 0 && csd.get(k + 2) == 1 && (csd.get(k + 3) & 0x1f) == 7) { idc = csd.get(k + 4) & 255; break; }
            } else if (mime.contains("hevc")) {
              for (int k = 0; k + 7 < csd.limit(); k++)
                if (csd.get(k) == 0 && csd.get(k + 1) == 0 && csd.get(k + 2) == 1 && ((csd.get(k + 3) >> 1) & 0x3f) == 33) { idc = csd.get(k + 6) & 0x1f; break; }
            }
          }
          ret.put("profileIdc", idc);
          if (f.containsKey("frame-rate")) { try { ret.put("fps", f.getInteger("frame-rate")); } catch (Exception e) { ret.put("fps", (int) f.getFloat("frame-rate")); } }
          android.media.MediaFormat q = android.media.MediaFormat.createVideoFormat(mime, f.getInteger("width"), f.getInteger("height"));
          if (prof >= 0) q.setInteger("profile", prof);
          String dec = new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).findDecoderForFormat(q);
          ret.put("decoder", dec);
          break;
        }
        call.resolve(ret);
      } catch (Exception e) {
        call.reject("não consegui ler o vídeo: " + e.getMessage());
      } finally {
        ex.release();
      }
    }).start();
  }

  /** Confere quais arquivos ainda abrem (permissão guardada e arquivo no lugar). */
  @PluginMethod
  public void checkUris(PluginCall call) {
    JSArray in = call.getArray("uris");
    ContentResolver cr = getContext().getContentResolver();
    JSArray out = new JSArray();
    try {
      for (int k = 0; k < in.length(); k++) {
        JSObject o = new JSObject();
        String s = in.getString(k);
        o.put("uri", s);
        boolean ok = false;
        long size = -1;
        try (android.content.res.AssetFileDescriptor afd = cr.openAssetFileDescriptor(Uri.parse(s), "r")) {
          ok = afd != null;
          if (afd != null) size = afd.getLength();
        } catch (Exception ignored) {}
        if (ok && size < 0) size = MediaServer.size(cr, Uri.parse(s));
        o.put("ok", ok);
        o.put("size", size);
        out.put(o);
      }
    } catch (Exception e) { call.reject(e.getMessage()); return; }
    JSObject ret = new JSObject();
    ret.put("files", out);
    call.resolve(ret);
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
      o.put("size", MediaServer.size(cr, u));
      o.put("type", cr.getType(u));
      arr.put(o);
    }
    JSObject ret = new JSObject();
    ret.put("files", arr);
    call.resolve(ret);
  }

  // ---------- escolher a pasta do episódio: acha todos os vídeos e áudios dentro dela ----------
  @PluginMethod
  public void pickFolder(PluginCall call) {
    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
    startActivityForResult(call, i, "onFolder");
  }

  @ActivityCallback
  private void onFolder(PluginCall call, ActivityResult result) {
    if (call == null) return;
    if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
      call.reject("cancelado");
      return;
    }
    final Uri tree = result.getData().getData();
    final ContentResolver cr = getContext().getContentResolver();
    try { cr.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) {}
    new Thread(() -> {
      JSArray arr = new JSArray();
      try {
        walk(cr, tree, DocumentsContract.getTreeDocumentId(tree), 0, arr);
        JSObject ret = new JSObject();
        ret.put("files", arr);
        ret.put("name", treeName(tree));
        call.resolve(ret);
      } catch (Exception e) {
        call.reject("Não consegui ler a pasta: " + e.getMessage());
      }
    }).start();
  }

  private static final String[] MEDIA_EXT = {".mp4", ".mov", ".mxf", ".m4v", ".mts", ".wav", ".m4a", ".mp3", ".aac", ".flac", ".aif", ".aiff", ".ogg", ".opus"};

  private void walk(ContentResolver cr, Uri tree, String docId, int depth, JSArray arr) {
    if (depth > 6 || arr.length() > 4000) return;
    Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
    try (Cursor c = cr.query(kids, new String[] {DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE}, null, null, null)) {
      if (c == null) return;
      while (c.moveToNext()) {
        String id = c.getString(0), name = c.getString(1), mime = c.getString(2);
        if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) { walk(cr, tree, id, depth + 1, arr); continue; }
        String low = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        boolean media = mime != null && (mime.startsWith("video/") || mime.startsWith("audio/"));
        for (String e : MEDIA_EXT) if (low.endsWith(e)) media = true;
        if (!media || low.startsWith(".")) continue;
        JSObject o = new JSObject();
        o.put("name", name);
        o.put("uri", DocumentsContract.buildDocumentUriUsingTree(tree, id).toString());
        o.put("size", c.isNull(3) ? -1 : c.getLong(3));
        o.put("type", mime);
        arr.put(o);
      }
    } catch (Exception ignored) {}
  }

  private String treeName(Uri tree) {
    try {
      String id = DocumentsContract.getTreeDocumentId(tree);
      int k = id.lastIndexOf(':');
      String path = k >= 0 ? id.substring(k + 1) : id;
      return path.isEmpty() ? "Armazenamento" : path;
    } catch (Exception e) { return "Pasta"; }
  }

  // ---------- pasta de destino do render ----------
  @PluginMethod
  public void pickOutFolder(PluginCall call) {
    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
    startActivityForResult(call, i, "onOutFolder");
  }

  @ActivityCallback
  private void onOutFolder(PluginCall call, ActivityResult result) {
    if (call == null) return;
    if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
      call.reject("cancelado");
      return;
    }
    Uri tree = result.getData().getData();
    try {
      getContext().getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
    } catch (Exception ignored) {}
    JSObject ret = new JSObject();
    ret.put("uri", tree.toString());
    ret.put("name", treeName(tree));
    call.resolve(ret);
  }

  /** Copia o vídeo pronto para a pasta escolhida e apaga o temporário. Devolve o nome exibido. */
  private String copyToTree(File src, String tree, String mime) throws Exception {
    ContentResolver cr = getContext().getContentResolver();
    Uri t = Uri.parse(tree);
    Uri dir = DocumentsContract.buildDocumentUriUsingTree(t, DocumentsContract.getTreeDocumentId(t));
    Uri doc = DocumentsContract.createDocument(cr, dir, mime, src.getName());
    if (doc == null) throw new Exception("a pasta não aceitou o arquivo");
    long total = src.length(), done = 0; int last = -1;
    try (InputStream in = new FileInputStream(src); OutputStream os = cr.openOutputStream(doc, "w")) {
      byte[] buf = new byte[1 << 20]; int n;
      while ((n = in.read(buf)) > 0) {
        os.write(buf, 0, n); done += n;
        int pr = (int) (done * 100 / Math.max(1, total));
        if (pr != last) {
          last = pr;
          JSObject o = new JSObject(); o.put("progress", pr); o.put("copying", true);
          notifyListeners("progress", o, true);
          WorkService.update(getContext(), "Salvando na pasta · " + pr + "%", renderName, pr);
        }
      }
    }
    src.delete();
    String nm = src.getName();
    try (Cursor c = cr.query(doc, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
      if (c != null && c.moveToFirst()) nm = c.getString(0);
    } catch (Exception ignored) {}
    return (outLabel != null ? outLabel + "/" : "") + nm;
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
    long introFadeUs = job.optLong("introFadeUs", 0), outroFadeUs = job.optLong("outroFadeUs", 0);
    long editUs = 0;
    JSONArray clipsAll = job.getJSONArray("clips");
    for (int i = 0; i < clipsAll.length(); i++) editUs += clipsAll.getJSONObject(i).getLong("endUs") - clipsAll.getJSONObject(i).getLong("startUs");
    String name = job.optString("name", "Multicam.mp4");

    // vertical 9:16: a câmera 16:9 preenche a altura e é recortada no centro (o enquadramento move o recorte)
    Presentation pres = Presentation.createForWidthAndHeight(W, H, job.optBoolean("crop", false) ? Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP : Presentation.LAYOUT_SCALE_TO_FIT);
    final boolean useLut = job.optBoolean("lut", false);
    final int[][][] baseCube = useLut ? loadCube(ctx, job.optString("lutAsset", "cp/lut33.bin")) : null;
    SingleColorLut lut = useLut ? SingleColorLut.createFromCube(baseCube) : null;
    java.util.HashMap<String, SingleColorLut> graded = new java.util.HashMap<>();
    java.util.HashMap<String, float[]> cubes = new java.util.HashMap<>();

    List<EditedMediaItemSequence> seqs = new ArrayList<>();

    // vídeo: vinheta, cortes, encerramento
    if (!audioOnly) {
      List<EditedMediaItem> video = new ArrayList<>();
      String intro = job.optString("introVideo", "");
      // com transição, a vinheta entra só até o ponto em que começa a sumir; os últimos segundos vão por cima do vídeo (overlay)
      if (!intro.isEmpty()) video.add(introFadeUs > 0 ? videoItem(Uri.parse(intro), 0, introUs, ImmutableList.of(pres)) : videoItem(Uri.parse(intro), -1, -1, ImmutableList.of(pres)));
      JSONArray clips = job.getJSONArray("clips");
      for (int i = 0; i < clips.length(); i++) {
        JSONObject c = clips.getJSONObject(i);
        List<Effect> fx = new ArrayList<>();
        JSONObject gr = c.optJSONObject("gr");
        if (gr != null) {
          String key = gr.toString();
          SingleColorLut g = graded.get(key);
          if (g == null) { g = SingleColorLut.createFromCube(gradeCube(baseCube, gr, creative(job, gr, cubes))); graded.put(key, g); }
          fx.add(g);
        } else if (lut != null) fx.add(lut);
        JSONObject tf = c.optJSONObject("tf");
        if (tf != null) fx.add(new Framing((float) tf.optDouble("s", 100), (float) tf.optDouble("r", 0), (float) tf.optDouble("x", 0), (float) tf.optDouble("y", 0)));
        fx.add(pres);
        video.add(videoItem(Uri.parse(c.getString("uri")), c.getLong("startUs"), c.getLong("endUs"), fx));
      }
      String outro = job.optString("outroVideo", "");
      if (!outro.isEmpty()) video.add(outroFadeUs > 0 ? videoItem(Uri.parse(outro), outroFadeUs, -1, ImmutableList.of(pres)) : videoItem(Uri.parse(outro), -1, -1, ImmutableList.of(pres)));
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
      if (i == 0 && outroFadeUs <= 0 && !job.optString("outroAudio", "").isEmpty()) {
        items.add(audioItem(Uri.parse(job.getString("outroAudio")), -1, -1, 0f, -1));
      }
      seqs.add(EditedMediaItemSequence.withAudioFrom(items));
    }

    // encerramento com transição: o áudio dele começa junto com a entrada da imagem (alguns segundos antes do fim da conversa)
    String outroAudio = job.optString("outroAudio", "");
    if (outroFadeUs > 0 && !outroAudio.isEmpty()) {
      long at = Math.max(0, introUs + editUs - outroFadeUs);
      List<EditedMediaItem> items = new ArrayList<>();
      if (at > 0) items.add(audioItem(Uri.fromFile(silenceWav(ctx, at)), -1, -1, 0f, -1));
      items.add(audioItem(Uri.parse(outroAudio), -1, -1, 0f, -1));
      seqs.add(EditedMediaItemSequence.withAudioFrom(items));
    }

    Composition.Builder cb = new Composition.Builder(seqs);
    List<androidx.media3.effect.TextureOverlay> overlays = new ArrayList<>();
    JSONArray ov = job.optJSONArray("overlays");
    if (!audioOnly && introFadeUs > 0 && !job.optString("introVideo", "").isEmpty())
      overlays.add(new VideoFade(ctx, Uri.parse(job.getString("introVideo")), introUs, introUs, introFadeUs, false, W, H));
    if (!audioOnly && outroFadeUs > 0 && !job.optString("outroVideo", "").isEmpty())
      overlays.add(new VideoFade(ctx, Uri.parse(job.getString("outroVideo")), Math.max(0, introUs + editUs - outroFadeUs), 0, outroFadeUs, true, W, H));
    if (!audioOnly && ov != null && ov.length() > 0) overlays.add(new LowerThirds(ov, W, H));
    JSONObject tail = job.optJSONObject("tail");
    if (!audioOnly && tail != null) {
      overlays.add(new FrameSequence(ctx, tail.getString("dir"), tail.getInt("count"), tail.getDouble("fps"), tail.getLong("startUs"), W, H));
    }
    if (!overlays.isEmpty()) {
      cb.setEffects(new Effects(ImmutableList.of(), ImmutableList.of(new OverlayEffect(ImmutableList.copyOf(overlays)))));
    }
    Composition composition = cb.build();

    outTree = job.optString("outTree", "");
    outLabel = job.optString("outLabel", "");
    if (outTree.isEmpty()) outTree = null;
    File out;
    if (outTree != null) {
      File tmp = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
      if (tmp == null) tmp = ctx.getFilesDir();
      tmp.mkdirs();
      out = new File(tmp, name);
    } else out = outFile(ctx, name);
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
            if (poll != null) main.removeCallbacks(poll);
            poll = null;
            transformer = null;
            final File f = new File(outPath);
            final long size = f.length();
            if (outTree == null) {
              WorkService.end(getContext(), "render");
              MediaScannerConnection.scanFile(getContext(), new String[] {outPath}, null, null);
              JSObject o = new JSObject();
              o.put("path", outPath);
              o.put("sizeBytes", size);
              notifyListeners("done", o, true);
              return;
            }
            final String tree = outTree;
            new Thread(() -> {
              JSObject o = new JSObject();
              try {
                String shown = copyToTree(f, tree, outPath.endsWith(".m4a") ? "audio/mp4" : "video/mp4");
                o.put("path", shown);
                o.put("sizeBytes", size);
                o.put("inFolder", true);
                notifyListeners("done", o, true);
              } catch (Exception e) {
                MediaScannerConnection.scanFile(getContext(), new String[] {outPath}, null, null);
                o.put("path", outPath);
                o.put("sizeBytes", size);
                o.put("copyError", String.valueOf(e.getMessage()));
                notifyListeners("done", o, true);
              } finally {
                WorkService.end(getContext(), "render");
              }
            }).start();
          }

          @Override
          public void onError(Composition c, ExportResult r, ExportException e) {
            stopPoll();
            transformer = null;
            JSObject o = new JSObject();
            o.put("message", e.getMessage() + (e.getCause() != null ? " — " + e.getCause().getMessage() : "") + " [" + e.getErrorCodeName() + "]");
            notifyListeners("error", o, true);
          }
        })
        .build();
    transformer.start(composition, outPath);
    renderName = name;
    WorkService.begin(ctx, "render", "Renderizando vídeo", name, 0);
    startPoll();
  }

  private EditedMediaItem videoItem(Uri uri, long startUs, long endUs, List<Effect> fx) {
    MediaItem.Builder mb = new MediaItem.Builder().setUri(uri);
    if (startUs >= 0) {
      MediaItem.ClippingConfiguration.Builder cc = new MediaItem.ClippingConfiguration.Builder().setStartPositionUs(startUs);
      if (endUs > 0) cc.setEndPositionUs(endUs);
      mb.setClippingConfiguration(cc.build());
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
  private int[][][] loadCube(Context ctx, String asset) throws Exception {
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
    return cube;
  }

  /**
   * Correção de cor do plano "assada" num LUT 33³ (depois da conversão S-Log3, se houver).
   * Mesma conta do shader da prévia (index.html → grade()).
   */
  /** LUT criativo do usuário: 33³ RGB 8 bits, linhas = G, colunas = B*33+R (mesmo formato da prévia). */
  private static float[] creative(JSONObject job, JSONObject gr, java.util.HashMap<String, float[]> cache) {
    String id = gr.optString("lut", "");
    if (id.isEmpty() || gr.optDouble("li", 100) <= 0) return null;
    if (cache.containsKey(id)) return cache.get(id);
    JSONObject luts = job.optJSONObject("luts");
    if (luts == null || !luts.has(id)) return null;
    byte[] b = Base64.decode(luts.optString(id, ""), Base64.DEFAULT);
    if (b.length < 33 * 33 * 33 * 3) return null;
    float[] f = new float[b.length];
    for (int i = 0; i < b.length; i++) f[i] = (b[i] & 255) / 255f;
    cache.put(id, f);
    return f;
  }

  private static float lk(float[] c, int r, int g, int b, int k) { return c[((g * 33 + b) * 33 + r) * 3 + k]; }

  /** Busca trilinear no LUT criativo. */
  private static void sample(float[] c, float[] rgb) {
    float x = clamp01(rgb[0]) * 32f, y = clamp01(rgb[1]) * 32f, z = clamp01(rgb[2]) * 32f;
    int r0 = (int) x, g0 = (int) y, b0 = (int) z, r1 = Math.min(32, r0 + 1), g1 = Math.min(32, g0 + 1), b1 = Math.min(32, b0 + 1);
    float fr = x - r0, fg = y - g0, fb = z - b0;
    for (int k = 0; k < 3; k++) {
      float c00 = lk(c, r0, g0, b0, k) * (1 - fr) + lk(c, r1, g0, b0, k) * fr;
      float c10 = lk(c, r0, g1, b0, k) * (1 - fr) + lk(c, r1, g1, b0, k) * fr;
      float c01 = lk(c, r0, g0, b1, k) * (1 - fr) + lk(c, r1, g0, b1, k) * fr;
      float c11 = lk(c, r0, g1, b1, k) * (1 - fr) + lk(c, r1, g1, b1, k) * fr;
      rgb[k] = (c00 * (1 - fg) + c10 * fg) * (1 - fb) + (c01 * (1 - fg) + c11 * fg) * fb;
    }
  }
  private static float clamp01(float v) { return Math.max(0f, Math.min(1f, v)); }

  private static int[][][] gradeCube(int[][][] base, JSONObject gr, float[] cl) {
    float e = (float) gr.optDouble("e", 0), con = (float) gr.optDouble("c", 0) / 100f, hi = (float) gr.optDouble("h", 0) / 100f,
        sh = (float) gr.optDouble("s", 0) / 100f, sat = (float) gr.optDouble("a", 100) / 100f, tmp = (float) gr.optDouble("t", 0) / 100f,
        li = (float) gr.optDouble("li", 100) / 100f;
    int N = 33;
    int[][][] out = new int[N][N][N];
    float gain = (float) Math.pow(2, e);
    for (int r = 0; r < N; r++)
      for (int g = 0; g < N; g++)
        for (int b = 0; b < N; b++) {
          float R, G, B;
          if (base != null) { int v = base[r][g][b]; R = ((v >> 16) & 255) / 255f; G = ((v >> 8) & 255) / 255f; B = (v & 255) / 255f; }
          else { R = r / 32f; G = g / 32f; B = b / 32f; }
          if (cl != null) {
            float[] t = {R, G, B};
            sample(cl, t);
            R += (t[0] - R) * li; G += (t[1] - G) * li; B += (t[2] - B) * li;
          }
          R = expo(R, gain); G = expo(G, gain); B = expo(B, gain);
          R *= 1f + .12f * tmp; B *= 1f - .12f * tmp;
          R = (R - .5f) * (1f + con) + .5f; G = (G - .5f) * (1f + con) + .5f; B = (B - .5f) * (1f + con) + .5f;
          float L = .2126f * R + .7152f * G + .0722f * B;
          float d = hi * .25f * smooth(.45f, 1f, L) + sh * .25f * (1f - smooth(0f, .55f, L));
          R += d; G += d; B += d;
          L = .2126f * R + .7152f * G + .0722f * B;
          R = L + (R - L) * sat; G = L + (G - L) * sat; B = L + (B - L) * sat;
          out[r][g][b] = 0xFF000000 | (q(R) << 16) | (q(G) << 8) | q(B);
        }
    return out;
  }
  private static float expo(float c, float gain) { return (float) Math.pow(Math.pow(Math.max(c, 0f), 2.2) * gain, 1 / 2.2); }
  private static float smooth(float a, float b, float x) { float t = Math.max(0f, Math.min(1f, (x - a) / (b - a))); return t * t * (3f - 2f * t); }
  private static int q(float v) { return Math.round(Math.max(0f, Math.min(1f, v)) * 255f); }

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
        int dot = name.lastIndexOf('.');
        for (int k = 2; f.exists() && k < 100; k++) f = new File(dir, name.substring(0, dot) + " (" + k + ")" + name.substring(dot));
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
        int pr = st == Transformer.PROGRESS_STATE_AVAILABLE ? ph.progress : -1;
        o.put("progress", pr);
        notifyListeners("progress", o, true);
        WorkService.update(getContext(), "Renderizando vídeo" + (pr >= 0 ? " · " + pr + "%" : ""), renderName, pr);
        main.postDelayed(this, 700);
      }
    };
    main.post(poll);
  }

  private void stopPoll() {
    if (poll != null) main.removeCallbacks(poll);
    poll = null;
    WorkService.end(getContext(), "render");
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

  /**
   * Enquadramento do trecho, igual à prévia (CSS translate → rotate → scale, origem no centro):
   * zoom em %, rotação em graus (positivo = horário), posição em % da largura/altura do quadro.
   * O quadro de saída mantém o tamanho; o que sai da tela é cortado, o que falta fica preto.
   */
  private static final class Framing implements MatrixTransformation {
    private final float s, r, x, y;
    private float a = 16f / 9f;
    Framing(float s, float r, float x, float y) { this.s = s / 100f; this.r = r; this.x = x / 100f; this.y = y / 100f; }
    @Override
    public Size configure(int w, int h) { a = h > 0 ? (float) w / h : 1f; return new Size(w, h); }
    @Override
    public Matrix getMatrix(long presentationTimeUs) {
      Matrix m = new Matrix();
      m.postScale(s, s);
      m.postScale(a, 1f);      // NDC → unidades quadradas para girar sem deformar
      m.postRotate(-r);        // NDC tem y para cima: horário na tela = negativo aqui
      m.postScale(1f / a, 1f);
      m.postTranslate(2f * x, -2f * y);
      return m;
    }
  }

  /**
   * Transição da vinheta: mostra os quadros do vídeo por cima da edição durante durUs,
   * com opacidade 100% → 0% (abertura) ou 0% → 100% (encerramento).
   */
  private static final class VideoFade extends BitmapOverlay {
    private final android.media.MediaMetadataRetriever mr = new android.media.MediaMetadataRetriever();
    private final long at, src, dur;
    private final boolean in;
    private final int W, H;
    private final Bitmap empty;
    private Bitmap last;
    private long lastKey = Long.MIN_VALUE;

    VideoFade(Context ctx, Uri uri, long atUs, long srcUs, long durUs, boolean fadeIn, int W, int H) {
      this.at = atUs; this.src = srcUs; this.dur = durUs; this.in = fadeIn; this.W = W; this.H = H;
      empty = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
      try { mr.setDataSource(ctx, uri); } catch (Exception ignored) {}
    }

    private boolean on(long t) { return t >= at && t < at + dur; }

    @Override
    public Bitmap getBitmap(long t) {
      if (!on(t)) return empty;
      long key = (t - at) / 40_000L;   // um quadro a cada 40 ms basta para a transição
      if (key == lastKey && last != null) return last;
      lastKey = key;
      Bitmap b = null;
      long st = src + (t - at);
      try {
        if (android.os.Build.VERSION.SDK_INT >= 27) b = W >= H ? mr.getScaledFrameAtTime(st, android.media.MediaMetadataRetriever.OPTION_CLOSEST, W, H) : mr.getScaledFrameAtTime(st, android.media.MediaMetadataRetriever.OPTION_CLOSEST, H * 2, H);
        else b = mr.getFrameAtTime(st, android.media.MediaMetadataRetriever.OPTION_CLOSEST);
      } catch (Exception ignored) {}
      if (b == null) return last != null ? last : empty;
      if (b.getWidth() != W || b.getHeight() != H) {
        // preenche o quadro sem deformar (no vertical, recorta o centro da vinheta 16:9)
        float k = Math.max(W / (float) b.getWidth(), H / (float) b.getHeight());
        Bitmap o = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas cv = new android.graphics.Canvas(o);
        android.graphics.Matrix m = new android.graphics.Matrix();
        m.postScale(k, k);
        m.postTranslate((W - b.getWidth() * k) / 2f, (H - b.getHeight() * k) / 2f);
        cv.drawBitmap(b, m, new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
        b = o;
      }
      if (b.getConfig() != Bitmap.Config.ARGB_8888) b = b.copy(Bitmap.Config.ARGB_8888, false);
      last = b;
      return b;
    }

    @Override
    public OverlaySettings getOverlaySettings(long t) {
      float a = 0f;
      if (on(t)) { float k = (t - at) / (float) dur; a = in ? k : 1f - k; }
      return new StaticOverlaySettings.Builder().setAlphaScale(Math.max(0f, Math.min(1f, a))).build();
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
