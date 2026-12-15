package br.com.action.cpmulticam;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import androidx.core.app.NotificationCompat;
import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Cria os proxies num processo separado (":proxy"): se a decodificação por software
 * travar ou faltar memória, só este processo cai e o app continua aberto.
 * Avisa o app por broadcast (ACTION) com id, pct, fps, eta / done+uri / error.
 */
public class ProxyService extends Service {
  static final String ACTION = "br.com.action.cpmulticam.PROXY";
  private static final String CHANNEL = "multicam_proxy";
  private static final int ID = 4108;
  private final ExecutorService q = Executors.newSingleThreadExecutor();
  private final java.util.Map<String, ProxyMaker> run = new java.util.concurrent.ConcurrentHashMap<>();
  private int pending = 0;
  private PowerManager.WakeLock wake;

  @Override public IBinder onBind(Intent i) { return null; }

  private Notification note(String title, String text, int pct) {
    NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
    if (Build.VERSION.SDK_INT >= 26 && nm != null && nm.getNotificationChannel(CHANNEL) == null)
      nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Criação de proxy", NotificationManager.IMPORTANCE_LOW));
    return new NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.mipmap.ic_launcher_foreground)
        .setContentTitle(title).setContentText(text)
        .setOngoing(true).setOnlyAlertOnce(true)
        .setProgress(100, Math.max(0, pct), pct < 0)
        .build();
  }

  private void fg(String title, String text, int pct) {
    Notification n = note(title, text, pct);
    if (Build.VERSION.SDK_INT >= 35) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING);
    else if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
    else startForeground(ID, n);
  }

  private void send(Intent b) { b.setPackage(getPackageName()); sendBroadcast(b); }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    if (intent == null) { stopSelf(); return START_NOT_STICKY; }
    final String uri = intent.getStringExtra("uri"), name = intent.getStringExtra("name"), out = intent.getStringExtra("out");
    try { fg("Criando proxy", name == null ? "" : name, -1); } catch (Throwable ignored) {}
    if ("cancel".equals(intent.getAction())) {
      ProxyMaker pm = run.get(uri);
      if (pm != null) pm.cancel();
      return START_NOT_STICKY;
    }
    if (run.containsKey(uri)) return START_NOT_STICKY;
    if (wake == null) {
      PowerManager pmg = (PowerManager) getSystemService(POWER_SERVICE);
      wake = pmg.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "multicam:proxy");
      wake.acquire(12 * 60 * 60 * 1000L);
    }
    final ProxyMaker pm = new ProxyMaker();
    run.put(uri, pm);
    synchronized (this) { pending++; }
    q.execute(() -> {
      Intent b = new Intent(ACTION).putExtra("id", uri);
      try {
        File f = new File(out);
        if (!(f.exists() && f.length() > 0)) {
          pm.make(this, Uri.parse(uri), f, (pct, fps, eta) -> {
            send(new Intent(ACTION).putExtra("id", uri).putExtra("pct", pct).putExtra("fps", fps).putExtra("eta", eta));
            String left = eta < 0 ? "" : eta >= 3600 ? String.format(java.util.Locale.ROOT, " · faltam %dh%02d", eta / 3600, (eta % 3600) / 60) : eta >= 60 ? " · faltam " + (eta / 60) + " min" : " · falta menos de 1 min";
            try { ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(ID, note("Criando proxy · " + pct + "%" + left, name, pct)); } catch (Throwable ignored) {}
          });
        }
        b.putExtra("done", true).putExtra("uri", Uri.fromFile(f).toString()).putExtra("name", f.getName());
      } catch (Throwable e) {
        b.putExtra("error", e.getClass().getSimpleName() + ": " + e.getMessage());
      } finally {
        run.remove(uri);
        send(b);
        boolean last;
        synchronized (this) { pending--; last = pending <= 0; }
        if (last) {
          try { if (wake != null && wake.isHeld()) wake.release(); } catch (Throwable ignored) {}
          wake = null;
          stopForeground(true);
          stopSelf();
        }
      }
    });
    return START_NOT_STICKY;
  }
}
