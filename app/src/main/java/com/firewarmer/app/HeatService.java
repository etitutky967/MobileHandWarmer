package com.firewarmer.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

/**
 * Isıtmayı Activity'den bağımsız yürüten ön plan servisi.
 *
 * Neden servis + WakeLock?
 *  - Ekran kapanınca Android CPU'yu "derin uyku"ya sokar; thread'ler donar ve ısı biter.
 *    PARTIAL_WAKE_LOCK ekran kapalıyken bile CPU'yu uyanık tutar (ekranı açmaz).
 *  - Arka plandaki sıradan uygulamaları sistem bir süre sonra öldürür. Bildirim gösteren
 *    "foreground service" ise kullanıcının bilerek çalıştırdığı iş sayılır, öldürülmez.
 */
public class HeatService extends Service {

    public static final String ACTION_START = "com.firewarmer.START";
    public static final String ACTION_STOP = "com.firewarmer.STOP";
    public static final String ACTION_LEVEL = "com.firewarmer.LEVEL";
    public static final String EXTRA_LEVEL = "level";

    // Güvenlik sınırları (pil sıcaklığı, °C)
    static final float SOFT_LIMIT = 40f; // buradan sonra yük kademeli düşer
    static final float HARD_LIMIT = 45f; // burada tamamen durur
    static final int MIN_BATTERY = 15;   // şarjda değilken bu yüzdenin altında durur

    private static final String CHANNEL = "heat";
    private static final int NOTIF_ID = 1;

    // Activity durumu okuyabilsin diye basit statik durum
    static volatile boolean running = false;
    static volatile float temp = 0f;
    static volatile int batteryPct = 100;
    static volatile int effective = 0;
    static volatile String stopReason = null;
    static final HeatEngine engine = new HeatEngine();

    private PowerManager.WakeLock wakeLock;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final Runnable monitor = new Runnable() {
        @Override public void run() {
            checkSafety();
            if (running) {
                updateNotification();
                handler.postDelayed(this, 2000);
            }
        }
    };

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            stopHeating(null);
            return START_NOT_STICKY;
        }
        if (intent != null && intent.hasExtra(EXTRA_LEVEL)) {
            engine.setLevel(intent.getIntExtra(EXTRA_LEVEL, engine.getLevel()));
        }
        if (ACTION_START.equals(action) && !running) startHeating();
        return START_STICKY;
    }

    private void startHeating() {
        createChannel();
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, n);
        }
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FireWarmer:heat");
        wakeLock.acquire(4 * 60 * 60 * 1000L); // en fazla 4 saat, unutulursa diye
        stopReason = null;
        running = true;
        engine.start();
        handler.post(monitor);
    }

    private void stopHeating(String reason) {
        stopReason = reason;
        running = false;
        engine.stop();
        handler.removeCallbacks(monitor);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        if (reason != null) showStoppedNotification(reason);
        stopSelf();
    }

    private void checkSafety() {
        Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b == null) return;
        temp = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f;
        int lvl = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        batteryPct = lvl >= 0 ? lvl * 100 / scale : 100;
        int plug = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);

        if (!running) return;
        if (temp >= HARD_LIMIT) {
            stopHeating("Pil " + temp + " °C — güvenlik için durduruldu");
            return;
        }
        if (plug == 0 && batteryPct < MIN_BATTERY) {
            stopHeating("Pil %" + batteryPct + " — durduruldu");
            return;
        }
        float s = temp <= SOFT_LIMIT ? 1f : 1f - (temp - SOFT_LIMIT) / (HARD_LIMIT - SOFT_LIMIT);
        engine.setSafetyScale(s);
        effective = engine.effectiveLevel();
    }

    // ---------------- Bildirim ----------------

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Isıtma", NotificationManager.IMPORTANCE_LOW);
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(ch);
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, HeatService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return nb.setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentTitle("Isıtıcı çalışıyor — %" + engine.effectiveLevel())
                .setContentText(String.format("Pil %.1f °C, %%%d", temp, batteryPct))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(null, "Durdur", stopPi).build())
                .build();
    }

    private void updateNotification() {
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NOTIF_ID, buildNotification());
    }

    private void showStoppedNotification(String reason) {
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        Notification n = nb.setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("Isıtıcı durdu")
                .setContentText(reason)
                .setAutoCancel(true)
                .build();
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NOTIF_ID + 1, n);
    }

    @Override
    public void onDestroy() {
        if (running) stopHeating(null);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
