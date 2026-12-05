package com.agy.ui.overlay;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.DecelerateInterpolator;

/**
 * Floating draggable live-voice orb shown over other apps (e.g. Maps) when
 * Antigravity is backgrounded during an active voice session.
 * Tap returns to Antigravity; long-press toggles mic mute.
 */
public final class VoiceOverlayController {

    private static final String TAG = "VoiceOverlay";
    private static final int ORB_SIZE_DP = 58;
    private static final int EDGE_MARGIN_DP = 12;
    private static final long LONG_PRESS_MS = 480L;

    public interface Listener {
        void onOrbTapped();
        void onOrbLongPressed();
    }

    private final Context appContext;
    private final WindowManager windowManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Listener listener;

    private OrbView orbView;
    private WindowManager.LayoutParams layoutParams;
    private boolean showing = false;
    private boolean muted = false;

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

    public void show(final boolean isMuted) {
        runOnMain(new Runnable() {
            @Override
            public void run() {
                muted = isMuted;
                if (showing) {
                    if (orbView != null) {
                        orbView.setMuted(muted);
                    }
                    return;
                }
                if (windowManager == null || !canDrawOverlays(appContext)) {
                    return;
                }
                try {
                    int sizePx = dp(ORB_SIZE_DP);
                    int marginPx = dp(EDGE_MARGIN_DP);
                    DisplayMetrics dm = appContext.getResources().getDisplayMetrics();
                    int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                            : WindowManager.LayoutParams.TYPE_PHONE;
                    int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;

                    layoutParams = new WindowManager.LayoutParams(
                            sizePx, sizePx, type, flags, PixelFormat.TRANSLUCENT);
                    layoutParams.gravity = Gravity.TOP | Gravity.START;
                    layoutParams.x = Math.max(marginPx, dm.widthPixels - sizePx - marginPx);
                    layoutParams.y = Math.max(marginPx, dm.heightPixels / 3);

                    orbView = new OrbView(appContext);
                    orbView.setMuted(muted);
                    attachTouchHandler(orbView, sizePx, marginPx);

                    windowManager.addView(orbView, layoutParams);
                    showing = true;
                    orbView.startPulse();
                } catch (Throwable t) {
                    Log.w(TAG, "Failed to show voice overlay: " + t.getMessage());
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

    public void setMuted(final boolean isMuted) {
        runOnMain(new Runnable() {
            @Override
            public void run() {
                muted = isMuted;
                if (orbView != null) {
                    orbView.setMuted(isMuted);
                }
            }
        });
    }

    public boolean isShowing() {
        return showing;
    }

    private void cleanupView() {
        if (orbView != null) {
            orbView.stopPulse();
            if (showing && windowManager != null) {
                try {
                    windowManager.removeViewImmediate(orbView);
                } catch (Throwable ignored) {
                }
            }
        }
        orbView = null;
        layoutParams = null;
        showing = false;
    }

    private void attachTouchHandler(final OrbView view, final int sizePx, final int marginPx) {
        final int touchSlop = ViewConfiguration.get(appContext).getScaledTouchSlop();
        view.setOnTouchListener(new View.OnTouchListener() {
            private int startX, startY;
            private float downRawX, downRawY;
            private boolean moved = false;
            private boolean longPressed = false;

            private final Runnable longPressRunnable = new Runnable() {
                @Override
                public void run() {
                    if (!moved && showing && orbView != null) {
                        longPressed = true;
                        orbView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                        if (listener != null) {
                            listener.onOrbLongPressed();
                        }
                    }
                }
            };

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
                        moved = false;
                        longPressed = false;
                        mainHandler.postDelayed(longPressRunnable, LONG_PRESS_MS);
                        return true;

                    case MotionEvent.ACTION_MOVE:
                        float dx = event.getRawX() - downRawX;
                        float dy = event.getRawY() - downRawY;
                        if (!moved && (dx * dx + dy * dy) > (touchSlop * touchSlop)) {
                            moved = true;
                            mainHandler.removeCallbacks(longPressRunnable);
                        }
                        if (moved) {
                            DisplayMetrics dm = appContext.getResources().getDisplayMetrics();
                            int nextX = Math.round(startX + dx);
                            int nextY = Math.round(startY + dy);
                            layoutParams.x = clamp(nextX, 0, Math.max(0, dm.widthPixels - sizePx));
                            layoutParams.y = clamp(nextY, marginPx, Math.max(marginPx, dm.heightPixels - sizePx - marginPx));
                            try {
                                windowManager.updateViewLayout(v, layoutParams);
                            } catch (Throwable ignored) {
                            }
                        }
                        return true;

                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        mainHandler.removeCallbacks(longPressRunnable);
                        if (moved) {
                            snapToEdge(v, sizePx, marginPx);
                        } else if (!longPressed && event.getActionMasked() == MotionEvent.ACTION_UP) {
                            if (listener != null) {
                                listener.onOrbTapped();
                            }
                        }
                        return true;

                    default:
                        return false;
                }
            }
        });
    }

    private void snapToEdge(final View view, int sizePx, int marginPx) {
        if (layoutParams == null || windowManager == null) {
            return;
        }
        DisplayMetrics dm = appContext.getResources().getDisplayMetrics();
        int midX = (dm.widthPixels - sizePx) / 2;
        int targetX = layoutParams.x < midX
                ? marginPx
                : Math.max(marginPx, dm.widthPixels - sizePx - marginPx);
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
        float density = appContext.getResources().getDisplayMetrics().density;
        return Math.round(dp * density);
    }

    private static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }

    /** Custom-drawn glowing voice orb matching Antigravity's live voice pill. */
    private static final class OrbView extends View {
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint orbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint slashPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        private float pulseScale = 1.0f;
        private boolean isMuted = false;
        private ValueAnimator pulseAnim;

        OrbView(Context context) {
            super(context);
            ringPaint.setColor(Color.parseColor("#E81B2029"));
            ringPaint.setStyle(Paint.Style.FILL);

            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(context.getResources().getDisplayMetrics().density * 1.5f);

            slashPaint.setColor(Color.parseColor("#F8FAFC"));
            slashPaint.setStyle(Paint.Style.STROKE);
            slashPaint.setStrokeCap(Paint.Cap.ROUND);
            slashPaint.setStrokeWidth(context.getResources().getDisplayMetrics().density * 2.2f);
        }

        void setMuted(boolean muted) {
            if (this.isMuted != muted) {
                this.isMuted = muted;
                if (muted) {
                    stopPulse();
                    pulseScale = 0.92f;
                } else {
                    startPulse();
                }
                invalidate();
            }
        }

        void startPulse() {
            if (isMuted || pulseAnim != null) {
                return;
            }
            pulseAnim = ValueAnimator.ofFloat(0.88f, 1.02f);
            pulseAnim.setDuration(1100L);
            pulseAnim.setRepeatMode(ValueAnimator.REVERSE);
            pulseAnim.setRepeatCount(ValueAnimator.INFINITE);
            pulseAnim.setInterpolator(new AccelerateDecelerateInterpolator());
            pulseAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(ValueAnimator animation) {
                    pulseScale = (Float) animation.getAnimatedValue();
                    invalidate();
                }
            });
            pulseAnim.start();
        }

        void stopPulse() {
            if (pulseAnim != null) {
                pulseAnim.cancel();
                pulseAnim = null;
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float outerR = Math.min(cx, cy) - borderPaint.getStrokeWidth();
            if (outerR <= 0f) {
                return;
            }

            borderPaint.setColor(isMuted
                    ? Color.parseColor("#CCEF4444")
                    : Color.parseColor("#44FFFFFF"));

            canvas.drawCircle(cx, cy, outerR, ringPaint);
            canvas.drawCircle(cx, cy, outerR, borderPaint);

            float orbR = outerR * 0.64f * pulseScale;
            int[] colors = isMuted
                    ? new int[]{Color.parseColor("#94A3B8"), Color.parseColor("#475569"), Color.parseColor("#334155")}
                    : new int[]{Color.parseColor("#93C5FD"), Color.parseColor("#3B82F6"), Color.parseColor("#1D4ED8")};
            orbPaint.setShader(new RadialGradient(
                    cx - orbR * 0.2f,
                    cy - orbR * 0.2f,
                    orbR * 1.15f,
                    colors,
                    new float[]{0f, 0.55f, 1f},
                    Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, orbR, orbPaint);

            if (isMuted) {
                float d = orbR * 0.48f;
                canvas.drawLine(cx - d, cy - d, cx + d, cy + d, slashPaint);
            }
        }
    }
}
