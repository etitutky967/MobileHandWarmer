package com.firewarmer.app;

/**
 * Telefonu ısıtan "boş iş" motoru.
 *
 * Her çekirdek için bir thread açar. Her thread 100 ms'lik pencerelerle çalışır:
 * pencerenin %level kadarında kayan nokta matematiği yapar (CPU tam yük),
 * kalanında uyur. Böylece ısıyı yüzde olarak ayarlayabiliyoruz (duty cycle).
 *
 * Isı neden oluşur? CPU her saat darbesinde transistörleri anahtarlar; her
 * anahtarlamada kapasitansları doldurup boşaltır (P ≈ C·V²·f). Çekirdekler
 * boştayken saat frekansı düşer ve uyku moduna girer; biz onları sürekli meşgul
 * edince işlemci en yüksek frekans/gerilimde kalır ve harcanan enerjinin
 * neredeyse tamamı ısıya dönüşür.
 */
public class HeatEngine {

    private static final long WINDOW_NS = 100_000_000L; // 100 ms

    private Thread[] workers;
    private volatile boolean running = false;
    private volatile int level = 70;        // kullanıcının istediği yüzde
    private volatile float safetyScale = 1f; // sıcaklık korumasının çarpanı (0..1)

    // JIT'in hesabı "işe yaramaz" diye silmesini engellemek için sonucu buraya yazıyoruz.
    @SuppressWarnings("unused")
    private static volatile double sink;

    public void setLevel(int percent) {
        level = Math.max(0, Math.min(100, percent));
    }

    public int getLevel() { return level; }

    public void setSafetyScale(float s) {
        safetyScale = Math.max(0f, Math.min(1f, s));
    }

    public int effectiveLevel() {
        return Math.round(level * safetyScale);
    }

    public boolean isRunning() { return running; }

    public synchronized void start() {
        if (running) return;
        running = true;
        int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
        workers = new Thread[cores];
        for (int i = 0; i < cores; i++) {
            final int seed = i + 1;
            workers[i] = new Thread(() -> work(seed), "heat-" + i);
            workers[i].setPriority(Thread.NORM_PRIORITY);
            workers[i].start();
        }
    }

    public synchronized void stop() {
        running = false;
        if (workers != null) {
            for (Thread t : workers) t.interrupt();
            workers = null;
        }
    }

    private void work(int seed) {
        double x = seed * 0.6180339887;
        double acc = 0;
        while (running) {
            long windowStart = System.nanoTime();
            long busyNs = WINDOW_NS * effectiveLevel() / 100;
            long busyUntil = windowStart + busyNs;

            // Meşgul kısım: kontrolü her 4096 adımda bir yap, döngü maliyeti düşük kalsın.
            while (System.nanoTime() < busyUntil && running) {
                for (int i = 0; i < 4096; i++) {
                    x = x * 1.0000001 + 0.0000001;
                    acc += Math.sqrt(x) * Math.sin(acc + i) + Math.cos(x);
                    if (x > 1e6) x = 0.5;
                }
            }
            sink = acc;

            // Boş kısım: pencerenin geri kalanında uyu.
            long sleepNs = WINDOW_NS - (System.nanoTime() - windowStart);
            if (sleepNs > 0) {
                try {
                    Thread.sleep(sleepNs / 1_000_000L, (int) (sleepNs % 1_000_000L));
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }
}
