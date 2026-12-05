package com.agy.ui.overlay;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.DecelerateInterpolator;

/**
 * Native WindowManager floating pill for live voice mode:
 * [ Color-shifting Orb (tap -> return to app) | Mic (tap -> mute) | Red X (tap -> end) ].
 * Uses a native View instead of a second WebView so it always renders reliably
 * over other apps when MainActivity is stopped.
 */
public final class VoiceOverlayController {

    private static final String TAG = "VoiceOverlay";
    private static final int PILL_WIDTH_DP = 152;
    private static final int PILL_HEIGHT_DP = 54;
    private static final int EDGE_MARGIN_DP = 12;

    public interface Listener {
        void onOrbTapped();
        void onMuteTapped();
        void onEndTapped();
    }

    private final Context appContext;
    private final WindowManager windowManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Listener listener;

    private PillView pillView;
    private WindowManager.LayoutParams layoutParams;
    private boolean showing = false;
    private boolean muted = false;
    private String voiceState = "listening";

    public VoiceOverlayController(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.windowManager = (WindowManager) this.appContext.getSystemService(Context.WINDOW_SERVICE);
        this.listener = listener;
    }

    public static boolean canDrawOverlays(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        try {
            return Settings.canDrawOverlays(context);
        } catch (Throwable t) {
            return false;
        }
    }

    public void show(final boolean isMuted, final String state) {
        runOnMain(new Runnable() {
            @Override
            public void run() {
                muted = isMuted;
                voiceState = state != null ? state : "listening";
                if (showing) {
                    if (pillView != null) {
                        pillView.updateState(muted, voiceState);
                    }
                    return;
                }
                if (windowManager == null) {
                    Log.w(TAG, "show skipped: windowManager is null");
                    return;
                }
                if (!canDrawOverlays(appContext)) {
                    Log.w(TAG, "show skipped: SYSTEM_ALERT_WINDOW not granted");
                    return;
                }
                try {
                    int wPx = dp(PILL_WIDTH_DP);
                    int hPx = dp(PILL_HEIGHT_DP);
                    int marginPx = dp(EDGE_MARGIN_DP);
                    DisplayMetrics dm = appContext.getResources().getDisplayMetrics();
                    int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                            : WindowManager.LayoutParams.TYPE_PHONE;
                    int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;

                    layoutParams = new WindowManager.LayoutParams(
                            wPx, hPx, type, flags, PixelFormat.TRANSLUCENT);
                    layoutParams.gravity = Gravity.TOP | Gravity.START;
                    layoutParams.x = Math.max(marginPx, dm.widthPixels - wPx - marginPx);
                    layoutParams.y = Math.max(marginPx, dm.heightPixels / 3);

                    pillView = new PillView(appContext);
                    pillView.updateState(muted, voiceState);
                    attachTouchHandler(pillView, wPx, hPx, marginPx);

                    windowManager.addView(pillView, layoutParams);
                    showing = true;
                    pillView.startAnim();
                    Log.i(TAG, "Native voice overlay shown");
                } catch (Throwable t) {
                    Log.w(TAG, "Failed to show voice overlay: " + t.getMessage(), t);
                    cleanupView();
                }
            }
        });
    }

    public void hide() {
        runOnMain(new Runnable() {
            @Override
            public void run() {
                cleanupView();
            }
        });
    }

    public void updateState(final boolean isMuted, final String state) {
        runOnMain(new Runnable() {
            @Override
            public void run() {
                muted = isMuted;
                voiceState = state != null ? state : "listening";
                if (pillView != null) {
                    pillView.updateState(muted, voiceState);
                }
            }
        });
    }

    public boolean isShowing() {
        return showing;
    }

    private void cleanupView() {
        if (pillView != null) {
            pillView.stopAnim();
            if (showing && windowManager != null) {
                try {
                    windowManager.removeViewImmediate(pillView);
                } catch (Throwable ignored) {
                }
            }
        }
        pillView = null;
        layoutParams = null;
        showing = false;
    }

    private void attachTouchHandler(final PillView view, final int wPx, final int hPx, final int marginPx) {
        final int touchSlop = ViewConfiguration.get(appContext).getScaledTouchSlop();
        view.setOnTouchListener(new View.OnTouchListener() {
            private int startX, startY;
            private float downRawX, downRawY, downLocalX;
            private boolean moved = false;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (layoutParams == null || windowManager == null) {
                    return false;
                }
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = layoutParams.x;
                        startY = layoutParams.y;
                        downRawX = event.getRawX();
                        downRawY = event.getRawY();
                        downLocalX = event.getX();
                        moved = false;
                        return true;

                    case MotionEvent.ACTION_MOVE:
                        float dx = event.getRawX() - downRawX;
                        float dy = event.getRawY() - downRawY;
                        if (!moved && (dx * dx + dy * dy) > (touchSlop * touchSlop)) {
                            moved = true;
                        }
                        if (moved) {
                            DisplayMetrics dm = appContext.getResources().getDisplayMetrics();
                            layoutParams.x = clamp(Math.round(startX + dx), 0, Math.max(0, dm.widthPixels - wPx));
                            layoutParams.y = clamp(Math.round(startY + dy), marginPx, Math.max(marginPx, dm.heightPixels - hPx - marginPx));
                            try {
                                windowManager.updateViewLayout(v, layoutParams);
                            } catch (Throwable ignored) {
                            }
                        }
                        return true;

                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (moved) {
                            snapToEdge(v, wPx, marginPx);
                        } else if (event.getActionMasked() == MotionEvent.ACTION_UP && listener != null) {
                            int width = v.getWidth();
                            if (downLocalX < width * 0.38f) {
                                listener.onOrbTapped();
                            } else if (downLocalX < width * 0.68f) {
                                listener.onMuteTapped();
                            } else {
                                listener.onEndTapped();
                            }
                        }
                        return true;

                    default:
                        return false;
                }
            }
        });
    }

    private void snapToEdge(final View view, int wPx, int marginPx) {
        if (layoutParams == null || windowManager == null) {
            return;
        }
        DisplayMetrics dm = appContext.getResources().getDisplayMetrics();
        int midX = (dm.widthPixels - wPx) / 2;
        int targetX = layoutParams.x < midX
                ? marginPx
                : Math.max(marginPx, dm.widthPixels - wPx - marginPx);
        final int fromX = layoutParams.x;
        ValueAnimator anim = ValueAnimator.ofInt(fromX, targetX);
        anim.setDuration(180L);
        anim.setInterpolator(new DecelerateInterpolator());
        anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                if (!showing || layoutParams == null || windowManager == null) {
                    return;
                }
                layoutParams.x = (Integer) animation.getAnimatedValue();
                try {
                    windowManager.updateViewLayout(view, layoutParams);
                } catch (Throwable ignored) {
                }
            }
        });
        anim.start();
    }

    private void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            mainHandler.post(r);
        }
    }

    private int dp(int dp) {
        return Math.round(dp * appContext.getResources().getDisplayMetrics().density);
    }

    private static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }

    /**
     * Native Canvas-drawn capsule pill:
     * - Left: glowing color-shifting orb
     * - Center: mic / mic-off icon
     * - Right: red circular X button
     */
    private static final class PillView extends View {
        private final float density;
        private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pillBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint orbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint redBtnPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint xPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF pillRect = new RectF();
        private final RectF micBodyRect = new RectF();
        private final RectF micArcRect = new RectF();
        private final Path micArcPath = new Path();
        private final ArgbEvaluator colorEval = new ArgbEvaluator();

        private boolean muted = false;
        private String state = "listening";
        private float animPhase = 0f;
        private ValueAnimator phaseAnim;

        PillView(Context context) {
            super(context);
            density = context.getResources().getDisplayMetrics().density;

            pillPaint.setColor(Color.parseColor("#EB1C2028"));
            pillPaint.setStyle(Paint.Style.FILL);

            pillBorderPaint.setColor(Color.parseColor("#2AFFFFFF"));
            pillBorderPaint.setStyle(Paint.Style.STROKE);
            pillBorderPaint.setStrokeWidth(1.0f * density);

            iconPaint.setColor(Color.parseColor("#CBD5E1"));
            iconPaint.setStyle(Paint.Style.STROKE);
            iconPaint.setStrokeCap(Paint.Cap.ROUND);
            iconPaint.setStrokeWidth(1.8f * density);

            redBtnPaint.setColor(Color.parseColor("#D63638"));
            redBtnPaint.setStyle(Paint.Style.FILL);

            xPaint.setColor(Color.WHITE);
            xPaint.setStyle(Paint.Style.STROKE);
            xPaint.setStrokeCap(Paint.Cap.ROUND);
            xPaint.setStrokeWidth(2.0f * density);
        }

        void updateState(boolean isMuted, String newState) {
            this.muted = isMuted;
            this.state = newState != null ? newState : "listening";
            if (isMuted) {
                stopAnim();
                animPhase = 0f;
            } else {
                startAnim();
            }
            invalidate();
        }

        void startAnim() {
            if (muted || phaseAnim != null) {
                return;
            }
            phaseAnim = ValueAnimator.ofFloat(0f, 1f);
            phaseAnim.setDuration(1800L);
            phaseAnim.setRepeatMode(ValueAnimator.REVERSE);
            phaseAnim.setRepeatCount(ValueAnimator.INFINITE);
            phaseAnim.setInterpolator(new AccelerateDecelerateInterpolator());
            phaseAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(ValueAnimator animation) {
                    animPhase = (Float) animation.getAnimatedValue();
                    invalidate();
                }
            });
            phaseAnim.start();
        }

        void stopAnim() {
            if (phaseAnim != null) {
                phaseAnim.cancel();
                phaseAnim = null;
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            if (w <= 0f || h <= 0f) {
                return;
            }

            float stroke = pillBorderPaint.getStrokeWidth();
            pillRect.set(stroke, stroke, w - stroke, h - stroke);
            float radius = (h - 2f * stroke) / 2f;
            canvas.drawRoundRect(pillRect, radius, radius, pillPaint);
            canvas.drawRoundRect(pillRect, radius, radius, pillBorderPaint);

            float orbCx = h * 0.50f;
            float orbCy = h * 0.50f;
            float baseOrbR = h * 0.25f;
            float pulseScale = muted ? 0.92f : (0.94f + 0.10f * animPhase);
            float orbR = baseOrbR * pulseScale;

            int cLight;
            int cMid;
            int cDark;
            int glowColor;
            if (muted) {
                cLight = Color.parseColor("#94A3B8");
                cMid = Color.parseColor("#64748B");
                cDark = Color.parseColor("#334155");
                glowColor = Color.parseColor("#2264748B");
            } else if ("connecting".equals(state)) {
                cLight = (Integer) colorEval.evaluate(animPhase, Color.parseColor("#FDE68A"), Color.parseColor("#93C5FD"));
                cMid = (Integer) colorEval.evaluate(animPhase, Color.parseColor("#F59E0B"), Color.parseColor("#3B82F6"));
                cDark = Color.parseColor("#B45309");
                glowColor = Color.parseColor("#55F59E0B");
            } else if ("speaking".equals(state)) {
                cLight = (Integer) colorEval.evaluate(animPhase, Color.parseColor("#67E8F9"), Color.parseColor("#C4B5FD"));
                cMid = (Integer) colorEval.evaluate(animPhase, Color.parseColor("#06B6D4"), Color.parseColor("#8B5CF6"));
                cDark = (Integer) colorEval.evaluate(animPhase, Color.parseColor("#0E7490"), Color.parseColor("#5B21B6"));
                glowColor = (Integer) colorEval.evaluate(animPhase, Color.parseColor("#6606B6D4"), Color.parseColor("#668B5CF6"));
            } else {
                cLight = (Integer) colorEval.evaluate(animPhase, Color.parseColor("#93C5FD"), Color.parseColor("#67E8F9"));
                cMid = (Integer) colorEval.evaluate(animPhase, Color.parseColor("#3B82F6"), Color.parseColor("#6366F1"));
                cDark = (Integer) colorEval.evaluate(animPhase, Color.parseColor("#1D4ED8"), Color.parseColor("#3730A3"));
                glowColor = (Integer) colorEval.evaluate(animPhase, Color.parseColor("#553B82F6"), Color.parseColor("#556366F1"));
            }

            float glowR = orbR * 1.85f;
            glowPaint.setShader(new RadialGradient(
                    orbCx, orbCy, glowR,
                    new int[]{glowColor, Color.TRANSPARENT},
                    new float[]{0.2f, 1f},
                    Shader.TileMode.CLAMP));
            canvas.drawCircle(orbCx, orbCy, glowR, glowPaint);

            orbPaint.setShader(new RadialGradient(
                    orbCx - orbR * 0.22f, orbCy - orbR * 0.22f, orbR * 1.15f,
                    new int[]{cLight, cMid, cDark},
                    new float[]{0f, 0.55f, 1f},
                    Shader.TileMode.CLAMP));
            canvas.drawCircle(orbCx, orbCy, orbR, orbPaint);

            float micCx = w * 0.54f;
            float micCy = h * 0.50f;
            float mw = 3.2f * density;
            float mh = 5.0f * density;
            iconPaint.setColor(muted ? Color.parseColor("#F87171") : Color.parseColor("#CBD5E1"));
            micBodyRect.set(micCx - mw, micCy - mh - 1.5f * density, micCx + mw, micCy + mh - 1.5f * density);
            canvas.drawRoundRect(micBodyRect, mw, mw, iconPaint);

            float arcR = 5.6f * density;
            micArcRect.set(micCx - arcR, micCy - arcR + 0.5f * density, micCx + arcR, micCy + arcR + 0.5f * density);
            micArcPath.reset();
            micArcPath.addArc(micArcRect, 0f, 180f);
            canvas.drawPath(micArcPath, iconPaint);
            canvas.drawLine(micCx, micCy + arcR + 0.5f * density, micCx, micCy + arcR + 3.2f * density, iconPaint);
            if (muted) {
                float s = 6.5f * density;
                canvas.drawLine(micCx - s, micCy - s, micCx + s, micCy + s, iconPaint);
            }

            float redR = (h - 10f * density) / 2f;
            float redCx = w - redR - 5f * density;
            float redCy = h * 0.50f;
            canvas.drawCircle(redCx, redCy, redR, redBtnPaint);
            float xr = 5.2f * density;
            canvas.drawLine(redCx - xr, redCy - xr, redCx + xr, redCy + xr, xPaint);
            canvas.drawLine(redCx + xr, redCy - xr, redCx - xr, redCy + xr, xPaint);
        }
    }
}
