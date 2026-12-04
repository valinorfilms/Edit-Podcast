package br.com.action.cpmulticam;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

/**
 * Serviço em primeiro plano: mantém o app vivo (e a CPU acordada) com a tela bloqueada
 * enquanto ele sincroniza, analisa áudio ou renderiza. Mostra o progresso na notificação.
 */
public class WorkService extends Service {

  static final String CHANNEL = "multicam_trabalho";
  static final int ID = 4107;
  private static PowerManager.WakeLock wake;

  // vários trabalhos podem pedir o serviço ao mesmo tempo (sincronização, render): ele só para quando todos terminam
  private static final java.util.Set<String> jobs = new java.util.HashSet<>();

  static synchronized void begin(Context ctx, String key, String title, String text, int progress) {
    boolean first = jobs.isEmpty();
    jobs.add(key);
    if (first) start(ctx, title, text, progress); else update(ctx, title, text, progress);
  }

  static synchronized void end(Context ctx, String key) {
    jobs.remove(key);
    if (jobs.isEmpty()) stop(ctx);
  }

  static void start(Context ctx, String title, String text, int progress) {
    Intent i = new Intent(ctx, WorkService.class);
    i.putExtra("title", title);
    i.putExtra("text", text);
    i.putExtra("progress", progress);
    ContextCompat.startForegroundService(ctx, i);
  }

  static void update(Context ctx, String title, String text, int progress) {
    NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
    if (nm != null) nm.notify(ID, build(ctx, title, text, progress));
  }

  static void stop(Context ctx) {
    ctx.stopService(new Intent(ctx, WorkService.class));
  }

  private static Notification build(Context ctx, String title, String text, int progress) {
    if (Build.VERSION.SDK_INT >= 26) {
      NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
      if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Trabalho em andamento", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Sincronização e render do Multicam mobile");
        nm.createNotificationChannel(ch);
      }
    }
    Intent open = ctx.getPackageManager().getLaunchIntentForPackage(ctx.getPackageName());
    PendingIntent pi = open == null ? null : PendingIntent.getActivity(ctx, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, CHANNEL)
        .setSmallIcon(R.mipmap.ic_launcher_foreground)
        .setContentTitle(title == null ? "Multicam mobile" : title)
        .setContentText(text == null ? "" : text)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setSilent(true)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE);
    if (pi != null) b.setContentIntent(pi);
    if (progress >= 0) b.setProgress(100, Math.min(100, progress), false);
    else b.setProgress(0, 0, true);
    return b.build();
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    String title = intent != null ? intent.getStringExtra("title") : null;
    String text = intent != null ? intent.getStringExtra("text") : null;
    int progress = intent != null ? intent.getIntExtra("progress", -1) : -1;
    Notification n = build(this, title, text, progress);
    if (Build.VERSION.SDK_INT >= 35) {
      startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING);
    } else if (Build.VERSION.SDK_INT >= 29) {
      startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
    } else {
      startForeground(ID, n);
    }
    if (wake == null) {
      PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
      wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "multicam:trabalho");
      wake.setReferenceCounted(false);
    }
    if (!wake.isHeld()) wake.acquire(6 * 60 * 60 * 1000L); // no máximo 6 h
    return START_NOT_STICKY;
  }

  @Override
  public void onTimeout(int startId, int fgsType) {
    stopSelf(); // limite do Android para serviços de processamento de mídia
  }

  @Override
  public void onDestroy() {
    if (wake != null && wake.isHeld()) wake.release();
    super.onDestroy();
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }
}
