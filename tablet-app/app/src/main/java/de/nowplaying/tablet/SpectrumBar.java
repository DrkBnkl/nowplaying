package de.nowplaying.tablet;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.util.Log;
import android.view.Choreographer;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;

/**
 * LED bar (spectrum) drawn on its own surface on top of the web page.
 *
 * Inside the WebView the bar costs a whole CPU core on the old tablet, because
 * the entire page is recomposited on every frame. Here it lives in its own
 * Surface, so the page does not need to be redrawn for it.
 *
 * Via NowPlayingApp.bar(...) the page reports whether the bar is allowed, the
 * address of the spectrum service and the three cover colours. The bar fetches
 * the data itself (Server-Sent Events from the Pi). Look and motion match the
 * bar in index.html (40 columns, 10 rows).
 *
 * Smooth: frames are drawn in step with the display (Choreographer), not after
 * Thread.sleep. The frames from the Pi arrive irregularly over Wi-Fi (two in
 * quick succession, then a gap), so they get evenly spaced timestamps, pass
 * through a buffer and are blended between two frames.
 *
 * The buffer adapts: it measures how late frames arrive and keeps just enough
 * delay for that (DELAY_MIN_NS..DELAY_MAX_NS); when Wi-Fi calms down it slowly
 * shrinks again. Should a frame still be too late, the bar does not freeze:
 * it keeps falling as if the sound were fading (COAST). A spectrum analyser
 * rises instantly anyway, so the late frame then just looks like a beat.
 *
 * Drawn sparingly: the dark grid and the fully lit bar are prepared as bitmaps.
 * A frame is only drawn when a column visibly changes, and then only the strip
 * of changed columns: copy the grid, copy the lit part of each column, draw
 * the peak.
 */
class SpectrumBar extends SurfaceView implements SurfaceHolder.Callback, Choreographer.FrameCallback {

    private static final int N = 40, M = 10;
    private static final long PERIOD_NS = 33_333_333L;      // 30 fps = rate of the data from the Pi
    // Adaptive buffer against Wi-Fi jitter: delay = largest recent lateness + margin
    private static final long DELAY_MIN_NS = 30_000_000L, DELAY_MAX_NS = 150_000_000L;
    private static final long DELAY_START_NS = 50_000_000L, DELAY_MARGIN_NS = 10_000_000L;
    private static final long LATE_DECAY_NS_PER_S = 5_000_000L;   // lateness is forgotten this fast
    private static final long SLACK_NS = 5_000_000L;        // tolerance before adjusting the speed
    private static final float CATCH_UP = 1.05f, HOLD_BACK = .9f;  // playback speed to shrink / grow the delay
    private static final long RESYNC_NS = 150_000_000L;     // larger deviation: restart the timing
    private static final long STALE_NS = 1_000_000_000L;    // no more data: bars fall
    private static final long SIGNAL_NS = 4_000_000_000L;   // keep showing this long without signal
    private static final long IDLE_MS = 200;                // bar off: check this often
    // Motion per 1/30 s: rise immediately, fraction of the fall to the new value, peak fall
    private static final float FALL = .6f, PEAK_DROP = .04f;
    private static final float COAST = .8f;                 // frame too late: values fade by this per 1/30 s
    private static final int[][] BANDS = {{0, 5}, {5, 8}, {8, 10}};  // rows [from, to) per colour
    private static final int CAP = 8;                       // frames in the buffer

    private volatile long lastData = 0, lastSignal = 0;     // System.nanoTime()
    private volatile long delay = DELAY_START_NS;           // desired playout delay (network thread sets it)
    private volatile boolean allowed = false, dialogOpen = false, displayOff = false;
    private volatile String url = "";
    private volatile int[] colors = {0xFF3E8C9C, 0xFFE9A24F, 0xFFF2E6D0};  // low, mid, high
    private volatile boolean alive = true, drawing = false;
    private HandlerThread drawThread;   // UI thread only

    // Buffer of received frames: network thread writes, drawing thread reads (under bufLock)
    private final Object bufLock = new Object();
    private final float[][] bufVal = new float[CAP][N];
    private final long[] bufAt = new long[CAP];
    private int bufHead = 0, bufCount = 0;

    // Used by the network thread only
    private final int[] raw = new int[256];
    private long lastStamp = 0, lastArrival = 0, peakLate = DELAY_START_NS - DELAY_MARGIN_NS;

    // Used by the drawing thread only
    private Choreographer choreo;
    private Handler loop;
    private final float[] lv = new float[N], pk = new float[N], tg = new float[N];
    private final int[] lit = new int[N], peak = new int[N], shown = new int[N];
    private boolean visible, first, full;
    private long prevFrame, play, newest;      // play: playout clock, in the timebase of the stamps
    private final float[] coast = new float[N];  // last values from the buffer, fading during a gap
    private int statFrames, statDry;             // for the log line every 30 s
    private long statSince;
    private final Runnable resume = new Runnable() {
        @Override
        public void run() { if (drawing) choreo.postFrameCallback(SpectrumBar.this); }
    };
    private final int[] colX0 = new int[N], colX1 = new int[N], rowY0 = new int[M], rowY1 = new int[M];
    private Bitmap gridBmp, litBmp;     // dark grid / all cells lit
    private int[] bmpColors;
    private final Paint copy = new Paint(), fill = new Paint();
    private final Rect dirty = new Rect(), part = new Rect();

    SpectrumBar(Context context) {
        super(context);
        setZOrderOnTop(true);
        getHolder().setFormat(PixelFormat.TRANSLUCENT);
        getHolder().addCallback(this);
        copy.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC));  // replace instead of blend
        Thread net = new Thread(new Runnable() {
            @Override
            public void run() {
                Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
                receive();
            }
        }, "nowplaying-spectrum");
        net.setDaemon(true);
        net.start();
    }

    /** From the page: bar allowed?, address of the spectrum service, colours as "#rrggbb". */
    void configure(boolean on, String spectrumUrl, String low, String mid, String high) {
        int[] c = colors.clone();
        String[] in = {low, mid, high};
        for (int i = 0; i < 3; i++) {
            try { c[i] = Color.parseColor(in[i]); } catch (Exception ignored) { /* keep old colour */ }
        }
        if (!Arrays.equals(c, colors)) colors = c;   // rebuild the grid only for new colours
        url = spectrumUrl == null ? "" : spectrumUrl;
        allowed = on && !url.isEmpty();
    }

    void setDialogOpen(boolean open) { dialogOpen = open; }

    void setDisplayOff(boolean off) { displayOff = off; }

    void shutdown() { alive = false; }

    private boolean wanted() { return alive && allowed && !dialogOpen && !displayOff; }

    // ------------------------------------------------------------- Data
    private void receive() {
        while (alive) {
            String u = url;
            if (wanted() && !u.isEmpty()) {
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(u).openConnection();
                    c.setConnectTimeout(4000);
                    c.setReadTimeout(10000);  // the Pi sends at least twice per second
                    c.setRequestProperty("Accept", "text/event-stream");
                    BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
                    String line;
                    lastStamp = 0;
                    while (wanted() && u.equals(url) && (line = r.readLine()) != null) {
                        if (line.startsWith("data:")) onData(line);
                    }
                } catch (Exception ignored) {
                    // service unreachable: try again shortly
                } finally {
                    if (c != null) c.disconnect();
                }
            }
            try { Thread.sleep(wanted() ? 2000 : 500); } catch (InterruptedException e) { return; }
        }
    }

    /** Parse "data: 0;120;530;..." without temporary objects and put it into the buffer. */
    private void onData(String line) {
        int n = 0, v = 0;
        for (int k = 5, len = line.length(); k <= len; k++) {
            char ch = k < len ? line.charAt(k) : ';';
            if (ch >= '0' && ch <= '9') {
                if (v < 100000) v = v * 10 + (ch - '0');
            } else if (ch == ';') {
                if (n < raw.length) raw[n++] = v;
                v = 0;
            }
        }
        if (n == 0) return;

        // Even timestamps: count on at 30 fps and only gently follow the actual
        // arrival. After a gap (the Pi sends silence only twice per second) or a
        // large deviation, start over.
        long now = System.nanoTime();
        long expect = lastStamp + PERIOD_NS, stamp;
        if (lastStamp == 0 || Math.abs(now - expect) > RESYNC_NS) stamp = now;
        else stamp = expect + (now - expect) / 8;
        stamp = Math.max(stamp, lastStamp + 1);
        lastStamp = stamp;

        // How late did this frame arrive compared with its even timestamp? The largest
        // recent lateness decides the delay; it is forgotten slowly when Wi-Fi calms down.
        long late = now - stamp;
        if (lastArrival != 0)
            peakLate -= (now - lastArrival) * LATE_DECAY_NS_PER_S / 1_000_000_000L;
        lastArrival = now;
        peakLate = Math.max(peakLate, DELAY_MIN_NS - DELAY_MARGIN_NS);
        if (late > peakLate) peakLate = late;
        delay = Math.max(DELAY_MIN_NS, Math.min(DELAY_MAX_NS, peakLate + DELAY_MARGIN_NS));

        float sum = 0;
        synchronized (bufLock) {
            if (bufCount == CAP) { bufHead = (bufHead + 1) % CAP; bufCount--; }  // drop the oldest
            int slot = (bufHead + bufCount) % CAP;
            float[] t = bufVal[slot];
            for (int i = 0; i < N; i++) {
                t[i] = Math.max(0f, Math.min(1f, raw[i * n / N] / 1000f));
                sum += t[i];
            }
            bufAt[slot] = stamp;
            bufCount++;
        }
        lastData = now;
        if (sum > .2f) lastSignal = now;
    }

    private static final int NONE = 0, OK = 1, DRY = 2;

    /**
     * Value at time t from the buffer, blended between two frames. DRY: t lies beyond
     * the newest frame (it is late); out stays untouched, newest is its timestamp.
     */
    private int sample(long t, float[] out) {
        synchronized (bufLock) {
            if (bufCount == 0) return NONE;
            // drop frames that are completely in the past
            while (bufCount >= 2 && bufAt[(bufHead + 1) % CAP] <= t) {
                bufHead = (bufHead + 1) % CAP;
                bufCount--;
            }
            newest = bufAt[(bufHead + bufCount - 1) % CAP];
            if (t > newest) return DRY;
            int a = bufHead, b = (a + 1) % CAP;
            float[] va = bufVal[a];
            long span = bufCount >= 2 ? bufAt[b] - bufAt[a] : 0;
            if (span <= 0 || span > RESYNC_NS || t <= bufAt[a]) {
                // a single frame, or after a gap: don't blend (rise stays immediate)
                System.arraycopy(va, 0, out, 0, N);
            } else {
                float f = (float) (t - bufAt[a]) / span;
                float[] vb = bufVal[b];
                for (int i = 0; i < N; i++) out[i] = va[i] + (vb[i] - va[i]) * f;
            }
            return OK;
        }
    }

    // ------------------------------------------------------------ Drawing
    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        HandlerThread t = new HandlerThread("nowplaying-bar", Process.THREAD_PRIORITY_DISPLAY);
        t.start();
        drawThread = t;
        new Handler(t.getLooper()).post(new Runnable() {
            @Override
            public void run() {
                choreo = Choreographer.getInstance();   // this thread's Choreographer
                loop = new Handler();
                gridBmp = null;     // new surface: rebuild bitmaps
                visible = false;
                first = true;
                full = true;
                prevFrame = 0;
                play = 0;
                Arrays.fill(lv, 0);
                Arrays.fill(pk, 0);
                Arrays.fill(coast, 0);
                Arrays.fill(shown, -1);
                drawing = true;
                choreo.postFrameCallback(SpectrumBar.this);
            }
        });
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        drawing = false;
        HandlerThread t = drawThread;
        drawThread = null;
        if (t != null) {
            t.quitSafely();
            try { t.join(500); } catch (InterruptedException ignored) { }
        }
    }

    /** One frame, in step with the display. */
    @Override
    public void doFrame(long frameNs) {
        if (!drawing) return;
        // Only show the bar while the Pi actually delivers a signal (music played directly on the WiiM: none)
        boolean show = wanted() && frameNs - lastSignal <= SIGNAL_NS;
        if (!show) {
            if (visible || first) {
                clear();
                visible = false;
                first = false;
                full = true;
                Arrays.fill(lv, 0);
                Arrays.fill(pk, 0);
                Arrays.fill(shown, -1);
            }
            prevFrame = 0;
            play = 0;
            loop.postDelayed(resume, IDLE_MS);
            return;
        }
        // Motion by the time actually elapsed, in units of 1/30 s
        long dt = prevFrame == 0 ? PERIOD_NS : Math.min(3 * PERIOD_NS, frameNs - prevFrame);
        float u = dt / (float) PERIOD_NS;
        prevFrame = frameNs;

        // Playout clock: runs at normal speed, slightly faster or slower to reach the desired
        // delay without visible jumps; restarts after a long gap
        long d = delay;
        if (play == 0 || frameNs - play > d + RESYNC_NS || play > frameNs) {
            play = frameNs - d;
        } else {
            long cur = frameNs - play;
            float speed = cur > d + SLACK_NS ? CATCH_UP : (cur < d - SLACK_NS ? HOLD_BACK : 1f);
            play += (long) (dt * speed);
        }

        float coastK = (float) Math.pow(COAST, u);
        int st = frameNs - lastData > STALE_NS ? NONE : sample(play, tg);
        statFrames++;
        if (st == DRY) statDry++;
        if (statSince == 0) statSince = frameNs;
        if (frameNs - statSince >= 30_000_000_000L) {
            Log.i("NowPlaying", String.format(java.util.Locale.ROOT, "bar: delay %d ms, late frames %.1f %%",
                    (frameNs - play) / 1_000_000L, 100f * statDry / statFrames));
            statFrames = statDry = 0;
            statSince = frameNs;
        }
        if (st == OK) {
            System.arraycopy(tg, 0, coast, 0, N);
        } else if (st == DRY) {
            // Frame is late: stop the clock at the newest frame (the delay grows by the wait)
            // and let the values fade instead of freezing them
            play = newest;
            for (int i = 0; i < N; i++) tg[i] = coast[i] *= coastK;
        } else {
            Arrays.fill(tg, 0);
            Arrays.fill(coast, 0);
        }
        float fallK = 1f - (float) Math.pow(1f - FALL, u), drop = PEAK_DROP * u;

        int[] col = colors;
        int from = N, to = -1;   // changed columns [from, to]
        for (int i = 0; i < N; i++) {
            // Rise immediately, fall within a few frames, peaks drop in just over 0.8 s
            lv[i] += (tg[i] - lv[i]) * (tg[i] > lv[i] ? 1f : fallK);
            pk[i] = lv[i] >= pk[i] ? lv[i] : Math.max(lv[i], pk[i] - drop);
            lit[i] = Math.round(lv[i] * M);
            peak[i] = Math.max(lit[i], Math.round(pk[i] * M)) - 1;
            int key = lit[i] * 16 + peak[i];
            if (shown[i] != key) {
                shown[i] = key;
                if (i < from) from = i;
                to = i;
            }
        }
        if (full || col != bmpColors) { from = 0; to = N - 1; }
        if (to >= 0) {
            if (paint(lit, peak, col, from, to)) { visible = true; full = false; }
            else full = true;   // not drawn: catch up on everything next time
        }
        if (drawing) choreo.postFrameCallback(this);
    }

    /** Clear the surface (transparent). */
    private void clear() {
        SurfaceHolder holder = getHolder();
        Canvas c = null;
        try {
            c = holder.lockCanvas();
            if (c != null) c.drawColor(0, PorterDuff.Mode.CLEAR);
        } catch (Exception ignored) {
        } finally {
            if (c != null) {
                try { holder.unlockCanvasAndPost(c); } catch (Exception ignored) { }
            }
        }
    }

    /** Build the grid and fully lit bar as bitmaps. Returns false if there was nothing to do. */
    private boolean prepare(int w, int h, int[] col) {
        if (gridBmp != null && gridBmp.getWidth() == w && gridBmp.getHeight() == h && col == bmpColors) return false;
        float gx = w * .006f, gy = h * .03f;
        float bw = (w - gx * (N - 1)) / N, sh = (h - gy * (M - 1)) / M;
        for (int i = 0; i < N; i++) {
            colX0[i] = Math.round(i * (bw + gx));
            colX1[i] = Math.round(i * (bw + gx) + bw);
        }
        for (int r = 0; r < M; r++) {
            float y = h - (r + 1) * sh - r * gy;
            rowY0[r] = Math.round(y);
            rowY1[r] = Math.round(y + sh);
        }
        if (gridBmp == null || gridBmp.getWidth() != w || gridBmp.getHeight() != h) {
            gridBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            litBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        }
        gridBmp.eraseColor(0);
        litBmp.eraseColor(0);
        Canvas g = new Canvas(gridBmp), l = new Canvas(litBmp);
        for (int b = 0; b < BANDS.length; b++) {
            for (int r = BANDS[b][0]; r < BANDS[b][1]; r++) {
                for (int i = 0; i < N; i++) {
                    fill.setColor((col[b] & 0x00FFFFFF) | 0x14000000);   // dark cell (8 %)
                    g.drawRect(colX0[i], rowY0[r], colX1[i], rowY1[r], fill);
                    fill.setColor(col[b]);
                    l.drawRect(colX0[i], rowY0[r], colX1[i], rowY1[r], fill);
                }
            }
        }
        bmpColors = col;
        return true;
    }

    /** Redraws columns [from, to] (everything on a new size or new colours). */
    private boolean paint(int[] lit, int[] peak, int[] col, int from, int to) {
        SurfaceHolder holder = getHolder();
        Rect frame = holder.getSurfaceFrame();
        int w = frame.width(), h = frame.height();
        if (w <= 1 || h <= 1) return false;
        Canvas c = null;
        try {
            if (prepare(w, h, col)) { from = 0; to = N - 1; }
            dirty.set(colX0[from], 0, colX1[to], h);
            c = holder.lockCanvas(dirty);   // the system may enlarge the area
            if (c == null || c.getWidth() != w || c.getHeight() != h) return false;
            c.drawBitmap(gridBmp, dirty, dirty, copy);
            fill.setColor(col[2]);
            for (int i = 0; i < N; i++) {
                if (colX1[i] <= dirty.left || colX0[i] >= dirty.right) continue;
                if (lit[i] > 0) {
                    part.set(colX0[i], rowY0[lit[i] - 1], colX1[i], h);
                    c.drawBitmap(litBmp, part, part, null);
                }
                if (peak[i] >= lit[i] && peak[i] >= 0)
                    c.drawRect(colX0[i], rowY0[peak[i]], colX1[i], rowY1[peak[i]], fill);
            }
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) {
                try { holder.unlockCanvasAndPost(c); } catch (Exception ignored) { }
            }
        }
    }
}
