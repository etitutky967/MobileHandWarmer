package com.firewarmer.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.opengl.GLSurfaceView;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.VideoView;

/**
 * Sadece arayüz: ateşi gösterir ve HeatService'i başlatır/durdurur.
 * Isıtma servis içinde çalıştığı için uygulama kapansa veya ekran kapansa da sürer.
 * Ekran parlaklığına dokunulmaz; ekran normal zaman aşımıyla kapanabilir.
 */
public class MainActivity extends Activity {

    private static final int REQ_VIDEO = 42;
    private static final String PREF_VIDEO = "video_uri";
    private static final String PREF_LEVEL = "level";
    private static final long PANEL_HIDE_MS = 8000; // AMOLED: sabit panel ekranda kalmasın

    private final FireRenderer renderer = new FireRenderer();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private GLSurfaceView glView;
    private VideoView videoView;
    private LinearLayout panel;
    private TextView status;
    private Button startBtn;
    private SeekBar seek;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        glView = new GLSurfaceView(this);
        glView.setEGLContextClientVersion(2);
        glView.setRenderer(renderer);
        glView.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);
        root.addView(glView, match());

        videoView = new VideoView(this);
        videoView.setVisibility(View.GONE);
        videoView.setOnPreparedListener(mp -> mp.setLooping(true));
        FrameLayout.LayoutParams vlp = match();
        vlp.gravity = Gravity.CENTER;
        root.addView(videoView, vlp);

        View touch = new View(this);
        touch.setOnClickListener(v -> {
            if (panel.getVisibility() == View.VISIBLE) panel.setVisibility(View.GONE);
            else showPanel();
        });
        root.addView(touch, match());

        panel = buildPanel();
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        plp.gravity = Gravity.BOTTOM;
        plp.setMargins(dp(12), dp(12), dp(12), dp(24));
        root.addView(panel, plp);

        setContentView(root);

        int lvl = getPreferences(MODE_PRIVATE).getInt(PREF_LEVEL, HeatService.engine.getLevel());
        HeatService.engine.setLevel(lvl);
        seek.setProgress(lvl);

        String saved = getPreferences(MODE_PRIVATE).getString(PREF_VIDEO, null);
        if (saved != null) showVideo(Uri.parse(saved));
        showPanel();
    }

    private LinearLayout buildPanel() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xB0000000);
        bg.setCornerRadius(dp(16));
        p.setBackground(bg);
        p.setOnClickListener(v -> showPanel());

        status = new TextView(this);
        status.setTextColor(0xFFDDDDDD);
        status.setTextSize(15);
        p.addView(status);

        TextView label = new TextView(this);
        label.setTextColor(0xFFFFC080);
        label.setText("Isı seviyesi");
        label.setPadding(0, dp(10), 0, 0);
        p.addView(label);

        seek = new SeekBar(this);
        seek.setMax(100);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean fromUser) {
                HeatService.engine.setLevel(v);
                getPreferences(MODE_PRIVATE).edit().putInt(PREF_LEVEL, v).apply();
                showPanel();
                updateStatus();
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        p.addView(seek);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        startBtn = new Button(this);
        startBtn.setOnClickListener(v -> toggleHeating());
        Button videoBtn = new Button(this);
        videoBtn.setText("Video seç");
        videoBtn.setOnClickListener(v -> pickVideo());
        Button animBtn = new Button(this);
        animBtn.setText("Animasyon");
        animBtn.setOnClickListener(v -> showAnimation());
        row.addView(startBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f));
        row.addView(videoBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(animBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        p.addView(row);

        TextView hint = new TextView(this);
        hint.setTextColor(0x88FFFFFF);
        hint.setTextSize(12);
        hint.setText("Ekranı kapatabilir veya uygulamadan çıkabilirsin; ısıtma bildirimden durdurulur. Pil "
                + (int) HeatService.HARD_LIMIT + " °C'ye ulaşırsa otomatik durur.");
        hint.setPadding(0, dp(6), 0, 0);
        p.addView(hint);
        return p;
    }

    private void toggleHeating() {
        Intent i = new Intent(this, HeatService.class);
        if (HeatService.running) {
            i.setAction(HeatService.ACTION_STOP);
            startService(i);
        } else {
            i.setAction(HeatService.ACTION_START).putExtra(HeatService.EXTRA_LEVEL, seek.getProgress());
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        }
        ui.postDelayed(this::updateStatus, 300);
    }

    // ---------------- Panel ----------------

    private final Runnable hidePanel = () -> panel.setVisibility(View.GONE);

    private void showPanel() {
        panel.setVisibility(View.VISIBLE);
        ui.removeCallbacks(hidePanel);
        ui.postDelayed(hidePanel, PANEL_HIDE_MS);
    }

    private final Runnable refresher = new Runnable() {
        @Override public void run() {
            updateStatus();
            ui.postDelayed(this, 1000);
        }
    };

    private void updateStatus() {
        boolean on = HeatService.running;
        startBtn.setText(on ? "Durdur" : "Isıtmayı başlat");
        renderer.setDetail(on ? HeatService.engine.effectiveLevel() : 40);
        StringBuilder sb = new StringBuilder();
        if (HeatService.temp > 0) {
            sb.append(String.format("Pil: %.1f °C   %%%d\n", HeatService.temp, HeatService.batteryPct));
        }
        sb.append("Seviye: %").append(HeatService.engine.getLevel());
        if (on) {
            sb.append("  (uygulanan %").append(HeatService.engine.effectiveLevel()).append(", ")
              .append(Runtime.getRuntime().availableProcessors()).append(" çekirdek)");
            if (HeatService.engine.effectiveLevel() < HeatService.engine.getLevel())
                sb.append("\nSıcaklık koruması yükü azaltıyor");
        } else {
            sb.append("  — kapalı");
        }
        if (HeatService.stopReason != null) sb.append("\n").append(HeatService.stopReason);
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
        getPreferences(MODE_PRIVATE).edit().remove(PREF_VIDEO).apply();
    }

    // ---------------- Yaşam döngüsü ----------------

    @Override
    protected void onResume() {
        super.onResume();
        glView.onResume();
        if (videoView.getVisibility() == View.VISIBLE) videoView.start();
        ui.post(refresher);
    }

    @Override
    protected void onPause() {
        // Sadece görüntü durur; ısıtma servis içinde devam eder.
        ui.removeCallbacks(refresher);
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
