package com.firewarmer.app;

import android.app.Activity;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.opengl.GLSurfaceView;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.VideoView;

public class MainActivity extends Activity {

    // --- Güvenlik sınırları (pil sıcaklığı, °C) ---
    // Lityum-iyon piller ~45 °C üstünde hızlı yaşlanır, 60 °C civarı tehlikelidir.
    private static final float SOFT_LIMIT = 40f; // buradan sonra yük kademeli düşer
    private static final float HARD_LIMIT = 45f; // burada tamamen durur
    private static final int MIN_BATTERY = 15;   // şarjda değilse bu yüzdenin altında durur

    private static final int REQ_VIDEO = 42;
    private static final String PREF_VIDEO = "video_uri";

    private final HeatEngine engine = new HeatEngine();
    private final FireRenderer renderer = new FireRenderer();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private GLSurfaceView glView;
    private VideoView videoView;
    private LinearLayout panel;
    private TextView status;
    private Button startBtn;
    private boolean wantRunning = false;
    private String stopReason = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = 1f; // tam parlaklık da ısıya katkı yapar
        getWindow().setAttributes(lp);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        glView = new GLSurfaceView(this);
        glView.setEGLContextClientVersion(2);
        glView.setRenderer(renderer);
        glView.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);
        root.addView(glView, match());

        videoView = new VideoView(this);
        videoView.setVisibility(View.GONE);
        videoView.setOnPreparedListener(mp -> {
            mp.setLooping(true);
            mp.setVolume(1f, 1f);
        });
        FrameLayout.LayoutParams vlp = match();
        vlp.gravity = Gravity.CENTER;
        root.addView(videoView, vlp);

        panel = buildPanel();
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        plp.gravity = Gravity.BOTTOM;
        plp.setMargins(dp(12), dp(12), dp(12), dp(24));
        root.addView(panel, plp);

        // Ekrana dokununca paneli gizle/göster
        View touch = new View(this);
        touch.setOnClickListener(v ->
                panel.setVisibility(panel.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
        root.addView(touch, 2, match()); // ateşin üstünde, panelin altında

        setContentView(root);

        String saved = getPreferences(MODE_PRIVATE).getString(PREF_VIDEO, null);
        if (saved != null) showVideo(Uri.parse(saved));
    }

    private LinearLayout buildPanel() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xB0000000);
        bg.setCornerRadius(dp(16));
        p.setBackground(bg);

        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setTextSize(15);
        p.addView(status);

        TextView label = new TextView(this);
        label.setTextColor(0xFFFFC080);
        label.setText("Isı seviyesi");
        label.setPadding(0, dp(10), 0, 0);
        p.addView(label);

        SeekBar seek = new SeekBar(this);
        seek.setMax(100);
        seek.setProgress(engine.getLevel());
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean fromUser) {
                engine.setLevel(v);
                updateStatus();
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        p.addView(seek);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        startBtn = new Button(this);
        startBtn.setText("Isıtmayı başlat");
        startBtn.setOnClickListener(v -> {
            wantRunning = !wantRunning;
            stopReason = null;
            applyRunning();
        });
        Button videoBtn = new Button(this);
        videoBtn.setText("Video seç");
        videoBtn.setOnClickListener(v -> pickVideo());
        Button animBtn = new Button(this);
        animBtn.setText("Animasyon");
        animBtn.setOnClickListener(v -> showAnimation());
        LinearLayout.LayoutParams w = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(startBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f));
        row.addView(videoBtn, w);
        row.addView(animBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        p.addView(row);

        TextView hint = new TextView(this);
        hint.setTextColor(0x99FFFFFF);
        hint.setTextSize(12);
        hint.setText("Ekrana dokun: paneli gizle/göster. Pil " + (int) HARD_LIMIT
                + " °C'ye ulaşırsa otomatik durur.");
        hint.setPadding(0, dp(6), 0, 0);
        p.addView(hint);
        return p;
    }

    // ---------------- Isıtma kontrolü ----------------

    private void applyRunning() {
        if (wantRunning) engine.start(); else engine.stop();
        startBtn.setText(wantRunning ? "Durdur" : "Isıtmayı başlat");
        updateStatus();
    }

    private final Runnable monitor = new Runnable() {
        @Override public void run() {
            checkSafety();
            ui.postDelayed(this, 2000);
        }
    };

    private void checkSafety() {
        Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b == null) return;
        float temp = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f;
        int lvl = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        int pct = lvl >= 0 ? lvl * 100 / scale : 100;
        int plug = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);

        lastTemp = temp;
        lastPct = pct;

        if (wantRunning && temp >= HARD_LIMIT) {
            wantRunning = false;
            stopReason = "Pil " + temp + " °C — güvenlik için durduruldu";
            applyRunning();
        } else if (wantRunning && plug == 0 && pct < MIN_BATTERY) {
            wantRunning = false;
            stopReason = "Pil %" + pct + " — durduruldu";
            applyRunning();
        }

        // 40 °C'den 45 °C'ye doğru yükü doğrusal olarak azalt
        float s = temp <= SOFT_LIMIT ? 1f : 1f - (temp - SOFT_LIMIT) / (HARD_LIMIT - SOFT_LIMIT);
        engine.setSafetyScale(s);
        renderer.setDetail(engine.effectiveLevel());
        updateStatus();
    }

    private float lastTemp = 0;
    private int lastPct = 100;

    private void updateStatus() {
        if (status == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append("Pil: ").append(String.format("%.1f", lastTemp)).append(" °C   %").append(lastPct);
        sb.append("\nSeviye: %").append(engine.getLevel());
        if (engine.isRunning()) {
            sb.append("  (uygulanan %").append(engine.effectiveLevel()).append(", ")
              .append(Runtime.getRuntime().availableProcessors()).append(" çekirdek)");
            if (engine.effectiveLevel() < engine.getLevel()) sb.append("\nSıcaklık koruması yükü azaltıyor");
        } else {
            sb.append("  — kapalı");
        }
        if (stopReason != null) sb.append("\n").append(stopReason);
        status.setText(sb.toString());
    }

    // ---------------- Video / animasyon ----------------

    private void pickVideo() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("video/*");
        startActivityForResult(i, REQ_VIDEO);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_VIDEO && res == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) { }
            getPreferences(MODE_PRIVATE).edit().putString(PREF_VIDEO, uri.toString()).apply();
            showVideo(uri);
        }
    }

    private void showVideo(Uri uri) {
        glView.setVisibility(View.GONE);
        videoView.setVisibility(View.VISIBLE);
        videoView.setVideoURI(uri);
        videoView.setOnErrorListener((mp, what, extra) -> { showAnimation(); return true; });
        videoView.start();
    }

    private void showAnimation() {
        videoView.stopPlayback();
        videoView.setVisibility(View.GONE);
        glView.setVisibility(View.VISIBLE);
        SharedPreferences.Editor e = getPreferences(MODE_PRIVATE).edit();
        e.remove(PREF_VIDEO).apply();
    }

    // ---------------- Yaşam döngüsü ----------------

    @Override
    protected void onResume() {
        super.onResume();
        glView.onResume();
        if (videoView.getVisibility() == View.VISIBLE) videoView.start();
        if (wantRunning) engine.start();
        ui.post(monitor);
    }

    @Override
    protected void onPause() {
        // Uygulama arka plana geçince ısıtma durur (cepte unutulup pili bitirmesin).
        engine.stop();
        ui.removeCallbacks(monitor);
        glView.onPause();
        if (videoView.isPlaying()) videoView.pause();
        super.onPause();
    }

    private FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
