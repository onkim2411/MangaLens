package com.onyu.mangalens;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 화면을 계속 지켜보다가, 화면이 바뀌고(스크롤 등) 멈추면 그 화면을 AI로 번역해서
 * 말풍선 위치에 번역문을 덮어 보여주는 서비스.
 */
public class TranslateService extends Service {

    public static final String ACTION_STOP = "com.onyu.mangalens.STOP";
    public static final String EXTRA_CODE = "code";
    public static final String EXTRA_DATA = "data";
    public static volatile boolean running = false;

    private static final String CHANNEL = "mangalens";
    private static final int NOTI_ID = 7;

    // 변화 감지용 축소 화면 크기와 기준값
    private static final int TW = 36, TH = 72;
    private static final int CELL_DIFF = 18;        // 칸 하나가 '바뀌었다'고 볼 밝기 차이
    private static final float MOVING = 0.03f;      // 기준 화면보다 이만큼 바뀌면 아직 움직이는 중 (작은 광고 애니메이션은 무시)
    private static final float CHANGED = 0.05f;     // 번역 당시 화면과 이만큼 다르면 새 화면
    private static final long STABLE_MS = 650;      // 이만큼 멈춰 있으면 번역 시작
    private static final long SETTLE_MS = 700;      // 번역을 그린 뒤 기준 화면을 다시 잡는 시간
    private static final long TICK_MS = 120;

    // 상태
    private static final int CHANGING = 0, TRANSLATING = 1, SETTLING = 2, SHOWN = 3;

    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread capThread;
    private Handler cap;
    private final ExecutorService net = Executors.newFixedThreadPool(2);

    private MediaProjection projection;
    private MediaProjection.Callback projectionCb;
    private VirtualDisplay virtualDisplay;
    private ImageReader reader;
    private int capW, capH, screenW, screenH;

    private WindowManager wm;
    private FrameLayout overlay;
    private TextView bubble;
    private WindowManager.LayoutParams bubbleLp;
    private boolean panelMode = true;
    private android.widget.ScrollView panel;
    private TextView panelText;

    // 아래 필드는 cap 스레드에서만 사용
    private Image pending;
    private Bitmap raw;            // 최근 프레임(행 패딩 포함)
    private ByteBuffer scratch;
    private long rawTime;
    private int[] prevThumb, refThumb, rawThumb;
    private long lastMove, settleUntil, clearedAt;
    private int state = CHANGING;
    private volatile int jobId = 0;
    private long translateStart = 0;
    private int lastShownSec = -1;
    private boolean paused = false;
    private long lastErrToast = 0;
    private volatile boolean shownEmptyHint = false;
    private final LinkedList<CacheEntry> cache = new LinkedList<>();

    private static final class CacheEntry {
        final int[] thumb;
        final List<Translator.Item> items;
        CacheEntry(int[] t, List<Translator.Item> i) { thumb = t; items = i; }
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        startForegroundNow();
        if (projection != null) return START_NOT_STICKY; // 이미 실행 중

        int code = intent.getIntExtra(EXTRA_CODE, 0);
        Intent data;
        if (Build.VERSION.SDK_INT >= 33) data = intent.getParcelableExtra(EXTRA_DATA, Intent.class);
        else data = intent.getParcelableExtra(EXTRA_DATA);
        if (data == null) { stopSelf(); return START_NOT_STICKY; }

        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        try {
            projection = mpm.getMediaProjection(code, data);
        } catch (Exception e) {
            projection = null;
        }
        if (projection == null) {
            Toast.makeText(this, "화면 캡처 권한을 받지 못했어요.", Toast.LENGTH_LONG).show();
            stopSelf();
            return START_NOT_STICKY;
        }
        projectionCb = new MediaProjection.Callback() {
            @Override public void onStop() { main.post(TranslateService.this::stopSelf); }
        };
        projection.registerCallback(projectionCb, main);

        running = true;
        setupOverlay();
        setupCapture();
        return START_NOT_STICKY;
    }

    /* ---------------- 알림(포그라운드 서비스) ---------------- */

    private void startForegroundNow() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "번역 실행 중", NotificationManager.IMPORTANCE_LOW));
        }
        Intent stop = new Intent(this, TranslateService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent openPi = PendingIntent.getActivity(this, 2, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("만화 번역 렌즈 실행 중")
                .setContentText("화면의 만화를 실시간으로 번역하고 있어요")
                .setContentIntent(openPi)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                        "번역 끄기", stopPi).build())
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTI_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTI_ID, n);
        }
    }

    /* ---------------- 화면 캡처 ---------------- */

    @SuppressWarnings("deprecation")
    private void setupCapture() {
        DisplayManager dmgr = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        Display display = dmgr.getDisplay(Display.DEFAULT_DISPLAY);
        DisplayMetrics dm = new DisplayMetrics();
        display.getRealMetrics(dm);
        screenW = dm.widthPixels;
        screenH = dm.heightPixels;
        float scale = Math.min(1f, 1080f / Math.min(screenW, screenH));
        capW = Math.max(2, Math.round(screenW * scale) / 2 * 2);
        capH = Math.max(2, Math.round(screenH * scale) / 2 * 2);

        capThread = new HandlerThread("capture");
        capThread.start();
        cap = new Handler(capThread.getLooper());

        reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3);
        reader.setOnImageAvailableListener(r -> {
            // 가장 최근 프레임만 하나 쥐고 있다가 tick에서 처리
            if (pending != null) { pending.close(); pending = null; }
            try { pending = r.acquireLatestImage(); } catch (Exception ignored) {}
        }, cap);

        virtualDisplay = projection.createVirtualDisplay("mangalens", capW, capH, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, cap);

        lastMove = SystemClock.uptimeMillis();
        cap.postDelayed(tick, 300);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!running) return;
            try {
                long now = SystemClock.uptimeMillis();
                if (pending != null) {
                    Image img = pending;
                    pending = null;
                    try { consumeFrame(img, now); } finally { img.close(); }
                }
                step(now);
            } catch (Exception ignored) {
            }
            if (running) cap.postDelayed(this, TICK_MS);
        }
    };

    private void consumeFrame(Image img, long now) {
        Image.Plane plane = img.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        int w = img.getWidth(), h = img.getHeight();

        int[] thumb = makeThumb(buf, w, h, pixelStride, rowStride);

        int rawW = rowStride / pixelStride;
        if (raw == null || raw.getWidth() != rawW || raw.getHeight() != h) {
            if (raw != null) raw.recycle();
            raw = Bitmap.createBitmap(rawW, h, Bitmap.Config.ARGB_8888);
        }
        // 기기에 따라 마지막 줄 패딩이 빠져 있어서, 넉넉한 버퍼에 옮긴 뒤 복사
        int need = rowStride * h;
        if (scratch == null || scratch.capacity() < need) scratch = ByteBuffer.allocateDirect(need);
        scratch.clear();
        buf.rewind();
        if (buf.remaining() > need) buf.limit(buf.position() + need);
        scratch.put(buf);
        scratch.position(0);
        scratch.limit(need);
        raw.copyPixelsFromBuffer(scratch);
        rawTime = now;
        rawThumb = thumb;

        // 프레임끼리가 아니라 '움직임 기준 화면'과 비교: 광고처럼 작은 부분만 계속 움직이면 멈춘 걸로 봄
        if (prevThumb == null || diffFraction(prevThumb, thumb) > MOVING) {
            prevThumb = thumb;
            lastMove = now;
        }

        if (paused) return;
        if (state == SETTLING) {
            refThumb = thumb; // 번역이 그려진 화면을 새 기준으로
        } else if ((state == SHOWN || state == TRANSLATING) && refThumb != null
                && diffFraction(refThumb, thumb) > CHANGED) {
            contentChanged();
        }
    }

    private static int[] makeThumb(ByteBuffer buf, int w, int h, int ps, int rs) {
        int[] t = new int[TW * TH];
        for (int ty = 0; ty < TH; ty++) {
            for (int tx = 0; tx < TW; tx++) {
                int sum = 0;
                for (int sy = 0; sy < 2; sy++) {
                    for (int sx = 0; sx < 2; sx++) {
                        int x = (int) ((tx + 0.25f + sx * 0.5f) * w / TW);
                        int y = (int) ((ty + 0.25f + sy * 0.5f) * h / TH);
                        int o = y * rs + x * ps;
                        int r = buf.get(o) & 0xff, g = buf.get(o + 1) & 0xff, b = buf.get(o + 2) & 0xff;
                        sum += (r + g + b) / 3;
                    }
                }
                t[ty * TW + tx] = sum / 4;
            }
        }
        return t;
    }

    static float diffFraction(int[] a, int[] b) {
        int n = 0;
        for (int i = 0; i < a.length; i++) if (Math.abs(a[i] - b[i]) > CELL_DIFF) n++;
        return n / (float) a.length;
    }

    /** 화면 내용이 바뀜 → 지금 번역은 버리고, 멈추길 기다림. */
    private void contentChanged() {
        jobId++;
        state = CHANGING;
        clearedAt = SystemClock.uptimeMillis();
        main.post(() -> { clearOverlay(); setBubble(paused ? "정지" : "대기"); });
    }

    private void step(long now) {
        if (paused) return;
        if (state == SETTLING && now > settleUntil) state = SHOWN;
        if (state == TRANSLATING) {
            // 번역 기다리는 시간을 동그라미에 초 단위로 표시
            final int sec = (int) ((now - translateStart) / 1000);
            if (sec != lastShownSec) {
                lastShownSec = sec;
                main.post(() -> setBubble("…" + sec + "s"));
            }
        }
        if (state == CHANGING && raw != null && rawThumb != null
                && now - lastMove > STABLE_MS
                && rawTime > clearedAt + 150) {
            startTranslate();
        }
    }

    private void startTranslate() {
        final int[] thumb = rawThumb;
        refThumb = thumb;

        // 화면이 통째로 검은색이면 캡처가 막힌 것(시크릿 탭, 보안 화면 등)
        int max = 0;
        for (int v : thumb) max = Math.max(max, v);
        if (max < 12) {
            state = SHOWN;
            main.post(() -> {
                setBubble("검정");
                Toast.makeText(this, "화면이 검게 캡처돼요. 시크릿 탭이나 보안 앱은 번역할 수 없어요.", Toast.LENGTH_LONG).show();
            });
            return;
        }

        for (CacheEntry ce : cache) {
            if (diffFraction(ce.thumb, thumb) < 0.01f) {
                cache.remove(ce);
                cache.addFirst(ce);
                show(ce.items);
                return;
            }
        }

        final Bitmap shot = Bitmap.createBitmap(raw, 0, 0, capW, capH);
        final int id = ++jobId;
        state = TRANSLATING;
        main.post(() -> setBubble("…"));
        final SharedPreferences p = Prefs.get(this);
        translateStart = SystemClock.uptimeMillis();
        lastShownSec = -1;
        net.execute(() -> {
            // 그새 화면이 바뀌어 필요 없어진 요청은 보내지 않음
            if (id != jobId) { shot.recycle(); return; }
            try {
                List<Translator.Item> items = Translator.translate(p, shot);
                shot.recycle();
                if (cap != null) cap.post(() -> onResult(id, thumb, items));
            } catch (Exception e) {
                shot.recycle();
                if (cap != null) cap.post(() -> onError(id, e));
            }
        });
    }

    private void onResult(int id, int[] thumb, List<Translator.Item> items) {
        cache.addFirst(new CacheEntry(thumb, items));
        while (cache.size() > 40) cache.removeLast();
        if (id != jobId || paused) return; // 그새 화면이 바뀜
        show(items);
    }

    private void show(List<Translator.Item> items) {
        state = SETTLING;
        settleUntil = SystemClock.uptimeMillis() + SETTLE_MS;
        final List<Translator.Item> copy = new ArrayList<>(items);
        main.post(() -> {
            drawOverlay(copy);
            // 동그라미에 찾은 말풍선 개수 표시 (0이면 글자를 못 찾은 것)
            setBubble(copy.size() + "개");
            if (copy.isEmpty() && !shownEmptyHint) {
                shownEmptyHint = true;
                Toast.makeText(this, "이 화면에서 번역할 글자를 못 찾았어요.", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void onError(int id, Exception e) {
        if (id != jobId) return;
        state = SHOWN; // 다음에 화면이 바뀔 때 다시 시도
        long now = SystemClock.uptimeMillis();
        final String msg = e.getMessage() == null ? e.toString() : e.getMessage();
        main.post(() -> {
            setBubble("!");
            // 오류 내용을 패널에 남겨서 캡처할 수 있게
            if (panel != null && panelText != null) {
                panelText.setText("⚠ 번역 오류\n" + msg);
                panel.setVisibility(View.VISIBLE);
            }
        });
        if (now - lastErrToast > 8000) {
            lastErrToast = now;
            main.post(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
        }
    }

    private void togglePause() {
        cap.post(() -> {
            paused = !paused;
            jobId++;
            state = CHANGING;
            clearedAt = SystemClock.uptimeMillis();
            lastMove = 0; // 다시 켜면 바로 번역
            final boolean pz = paused;
            main.post(() -> {
                clearOverlay();
                setBubble(pz ? "정지" : "번역");
                Toast.makeText(this, pz ? "번역 일시정지" : "번역 다시 시작", Toast.LENGTH_SHORT).show();
            });
        });
    }

    /* ---------------- 화면 위에 그리기 ---------------- */

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    @SuppressLint("ClickableViewAccessibility")
    private void setupOverlay() {
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);

        overlay = new FrameLayout(this);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        // 안드로이드 12+는 불투명도 0.8 이하인 겹친 창만 터치를 아래 앱으로 통과시켜 줌
        lp.alpha = 0.8f;
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        if (Build.VERSION.SDK_INT >= 30) lp.setFitInsetsTypes(0);
        wm.addView(overlay, lp);

        panelMode = !"overlay".equals(Prefs.get(this).getString(Prefs.MODE, "panel"));
        if (panelMode) {
            // 화면 아래 번역문 패널 (안에서 스크롤 가능)
            panel = new android.widget.ScrollView(this);
            GradientDrawable pbg = new GradientDrawable();
            pbg.setColor(0xF01E1E28);
            pbg.setCornerRadii(new float[]{dp(16), dp(16), dp(16), dp(16), 0, 0, 0, 0});
            panel.setBackground(pbg);
            panelText = new TextView(this);
            panelText.setTextColor(Color.WHITE);
            panelText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            panelText.setLineSpacing(dp(4), 1f);
            panelText.setPadding(dp(16), dp(12), dp(16), dp(16));
            panel.addView(panelText);
            WindowManager.LayoutParams plp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    Math.round(getResources().getDisplayMetrics().heightPixels * 0.3f),
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.TRANSLUCENT);
            plp.gravity = Gravity.BOTTOM;
            panel.setVisibility(View.GONE);
            wm.addView(panel, plp);
        }

        bubble = new TextView(this);
        bubble.setTextColor(Color.WHITE);
        bubble.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        bubble.setTypeface(Typeface.DEFAULT_BOLD);
        bubble.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xCC3F6DF6);
        bubble.setBackground(bg);
        setBubble("번역");
        int size = dp(50);
        bubbleLp = new WindowManager.LayoutParams(size, size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        bubbleLp.gravity = Gravity.TOP | Gravity.START;
        DisplayMetrics m = getResources().getDisplayMetrics();
        bubbleLp.x = m.widthPixels - size - dp(6);
        bubbleLp.y = m.heightPixels / 3;
        bubble.setOnTouchListener(new View.OnTouchListener() {
            float sx, sy; int ox, oy; boolean moved; long downAt;
            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        sx = e.getRawX(); sy = e.getRawY(); ox = bubbleLp.x; oy = bubbleLp.y;
                        moved = false; downAt = SystemClock.uptimeMillis();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = e.getRawX() - sx, dy = e.getRawY() - sy;
                        if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) moved = true;
                        if (moved) {
                            bubbleLp.x = ox + Math.round(dx);
                            bubbleLp.y = oy + Math.round(dy);
                            wm.updateViewLayout(bubble, bubbleLp);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!moved) {
                            if (SystemClock.uptimeMillis() - downAt > 600) {
                                stopSelf(); // 길게 누르면 종료
                            } else {
                                togglePause(); // 짧게 누르면 일시정지/다시 시작
                            }
                        }
                        return true;
                }
                return false;
            }
        });
        wm.addView(bubble, bubbleLp);
    }

    private void setBubble(String s) {
        if (bubble != null) bubble.setText(s);
    }

    private static final String NUMS = "①②③④⑤⑥⑦⑧⑨⑩⑪⑫⑬⑭⑮⑯⑰⑱⑲⑳";

    private static String num(int i) {
        return i < NUMS.length() ? String.valueOf(NUMS.charAt(i)) : "(" + (i + 1) + ")";
    }

    private void clearOverlay() {
        if (overlay != null) overlay.removeAllViews();
        if (panel != null) panel.setVisibility(View.GONE);
    }

    private void drawOverlay(List<Translator.Item> items) {
        if (overlay == null) return;
        overlay.removeAllViews();
        int[] loc = new int[2];
        overlay.getLocationOnScreen(loc);
        if (panelMode) { drawPanel(items, loc); return; }
        float sx = screenW / 1000f, sy = screenH / 1000f;
        int minW = dp(44), minH = dp(26);
        for (Translator.Item it : items) {
            float left = it.x0 * sx, top = it.y0 * sy;
            float w = (it.x1 - it.x0) * sx, h = (it.y1 - it.y0) * sy;
            if (w < h * 0.55f) { // 세로쓰기 말풍선처럼 좁고 긴 칸은 넓혀서 가로 한국어가 들어가게
                float nw = Math.min(h * 0.75f, w * 1.9f);
                left -= (nw - w) / 2f;
                w = nw;
            }
            if (w < minW) { left -= (minW - w) / 2f; w = minW; }
            if (h < minH) { top -= (minH - h) / 2f; h = minH; }
            left = Math.max(0, Math.min(screenW - w, left));
            top = Math.max(0, Math.min(screenH - h, top));

            TextView tv = new TextView(this);
            tv.setText(it.tr);
            tv.setTextColor(Color.BLACK);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setGravity(Gravity.CENTER);
            tv.setIncludeFontPadding(false);
            tv.setLineSpacing(0, 1.05f);
            int pad = dp(3);
            tv.setPadding(pad, pad, pad, pad);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.WHITE);
            bg.setCornerRadius(dp(10));
            tv.setBackground(bg);
            tv.setAutoSizeTextTypeUniformWithConfiguration(7, 22, 1, TypedValue.COMPLEX_UNIT_SP);
            FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(Math.round(w), Math.round(h));
            flp.leftMargin = Math.round(left) - loc[0];
            flp.topMargin = Math.round(top) - loc[1];
            overlay.addView(tv, flp);
        }
    }

    /** 줄글 모드: 말풍선엔 작은 번호만, 번역문은 아래 패널에. */
    private void drawPanel(List<Translator.Item> items, int[] loc) {
        if (panel == null) return;
        if (items.isEmpty()) { panel.setVisibility(View.GONE); return; }
        float sx = screenW / 1000f, sy = screenH / 1000f;
        StringBuilder sb = new StringBuilder();
        int size = dp(24);
        for (int i = 0; i < items.size(); i++) {
            Translator.Item it = items.get(i);
            if (i > 0) sb.append("\n");
            sb.append(num(i)).append("  ").append(it.tr);

            TextView mk = new TextView(this);
            mk.setText(String.valueOf(i + 1));
            mk.setTextColor(Color.WHITE);
            mk.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            mk.setTypeface(Typeface.DEFAULT_BOLD);
            mk.setGravity(Gravity.CENTER);
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(0xFFE5484D);
            mk.setBackground(bg);
            FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(size, size);
            int x = Math.round(it.x1 * sx) - size / 2; // 말풍선 오른쪽 위 모서리 (세로쓰기는 오른쪽부터 읽음)
            int y = Math.round(it.y0 * sy) - size / 2;
            flp.leftMargin = Math.max(0, Math.min(screenW - size, x)) - loc[0];
            flp.topMargin = Math.max(0, Math.min(screenH - size, y)) - loc[1];
            overlay.addView(mk, flp);
        }
        panelText.setText(sb.toString());
        panel.scrollTo(0, 0);
        panel.setVisibility(View.VISIBLE);
    }

    /* ---------------- 정리 ---------------- */

    @Override
    public void onDestroy() {
        running = false;
        jobId++;
        if (cap != null) {
            final Handler c = cap;
            c.removeCallbacksAndMessages(null);
            c.post(() -> {
                if (pending != null) { pending.close(); pending = null; }
                if (virtualDisplay != null) virtualDisplay.release();
                if (reader != null) reader.close();
                capThread.quitSafely();
            });
            cap = null;
        }
        if (projection != null) {
            try { projection.unregisterCallback(projectionCb); } catch (Exception ignored) {}
            try { projection.stop(); } catch (Exception ignored) {}
            projection = null;
        }
        net.shutdownNow();
        try { if (overlay != null) wm.removeView(overlay); } catch (Exception ignored) {}
        try { if (bubble != null) wm.removeView(bubble); } catch (Exception ignored) {}
        try { if (panel != null) wm.removeView(panel); } catch (Exception ignored) {}
        panel = null;
        overlay = null;
        bubble = null;
        super.onDestroy();
    }
}
