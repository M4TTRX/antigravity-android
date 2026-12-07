package com.agy.assistant;

import android.app.Dialog;
import android.app.assist.AssistContent;
import android.app.assist.AssistStructure;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.voice.VoiceInteractionSession;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.agy.core.CoreRuntimeState;
import com.agy.core.CoreServiceLauncher;
import com.agy.theme.ThemeManager;
import com.agy.ui.MainActivity;

import java.io.File;
import java.io.FileOutputStream;

/**
 * Native quick-sheet overlay for VoiceInteractionSession. Captures AssistStructure,
 * AssistContent, and screen bitmap strictly as opt-in attachments (unchecked by default)
 * while lazily warming CoreServerService in the background.
 */
public final class AgyVoiceInteractionSession extends VoiceInteractionSession {

    private static final String TAG = "AgyVoiceSession";
    private static final long STATUS_POLL_MS = 400L;
    private static final int MAX_SCREENSHOT_EDGE_PX = 1280;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private ThemeManager themeManager;

    private LinearLayout sheetCard;
    private TextView titleView;
    private TextView statusPill;
    private Button openAppButton;
    private Button closeButton;
    private LinearLayout chipsRow;
    private CheckBox screenTextChip;
    private CheckBox screenshotChip;
    private EditText promptInput;
    private Button voiceButton;
    private Button sendButton;

    private AssistStructureExtractor.ExtractedContext capturedContext;
    private File pendingScreenshotFile;
    private boolean handedOff = false;
    private int sessionGeneration = 0;
    private boolean pollingStatus = false;

    private final Runnable statusPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!pollingStatus) {
                return;
            }
            updateCoreStatusPill();
            if (CoreRuntimeState.serverUrl == null) {
                uiHandler.postDelayed(this, STATUS_POLL_MS);
            } else {
                pollingStatus = false;
            }
        }
    };

    public AgyVoiceInteractionSession(Context context) {
        super(context);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        themeManager = new ThemeManager(getContext());
    }

    @Override
    public View onCreateContentView() {
        Context ctx = getContext();
        if (themeManager == null) {
            themeManager = new ThemeManager(ctx);
        } else {
            themeManager.updateContext(ctx);
        }

        FrameLayout root = new FrameLayout(ctx);
        root.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // Translucent backdrop that dismisses the overlay when tapped.
        View scrim = new View(ctx);
        scrim.setBackgroundColor(0x66000000);
        scrim.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hide();
            }
        });
        root.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        sheetCard = new LinearLayout(ctx);
        sheetCard.setOrientation(LinearLayout.VERTICAL);
        sheetCard.setClickable(true);
        sheetCard.setFocusable(true);
        int padH = dp(16);
        int padV = dp(14);
        sheetCard.setPadding(padH, padV, padH, dp(18));

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        root.addView(sheetCard, cardLp);

        // Header row: Title + Core status pill + Open App + Close
        LinearLayout headerRow = new LinearLayout(ctx);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        sheetCard.addView(headerRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        titleView = new TextView(ctx);
        titleView.setText("Antigravity");
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        titleView.setTypeface(titleView.getTypeface(), android.graphics.Typeface.BOLD);
        headerRow.addView(titleView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        statusPill = new TextView(ctx);
        statusPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        statusPill.setPadding(dp(8), dp(3), dp(8), dp(3));
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        pillLp.setMarginStart(dp(8));
        headerRow.addView(statusPill, pillLp);

        View spacer = new View(ctx);
        headerRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        openAppButton = createCompactButton(ctx, "Open App");
        openAppButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                handoffToMainActivity(false, false);
            }
        });
        headerRow.addView(openAppButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(34)));

        closeButton = createCompactButton(ctx, "\u2715");
        closeButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hide();
            }
        });
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(dp(36), dp(34));
        closeLp.setMarginStart(dp(6));
        headerRow.addView(closeButton, closeLp);

        // Opt-in context chips row (hidden until screen context or screenshot arrives)
        chipsRow = new LinearLayout(ctx);
        chipsRow.setOrientation(LinearLayout.HORIZONTAL);
        chipsRow.setGravity(Gravity.CENTER_VERTICAL);
        chipsRow.setVisibility(View.GONE);
        LinearLayout.LayoutParams chipsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        chipsLp.topMargin = dp(10);
        sheetCard.addView(chipsRow, chipsLp);

        screenTextChip = new CheckBox(ctx);
        screenTextChip.setChecked(false);
        screenTextChip.setText("Screen text");
        screenTextChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        screenTextChip.setSingleLine(true);
        screenTextChip.setEllipsize(TextUtils.TruncateAt.END);
        screenTextChip.setVisibility(View.GONE);
        screenTextChip.setPadding(dp(4), dp(4), dp(10), dp(4));
        LinearLayout.LayoutParams textChipLp = new LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f);
        chipsRow.addView(screenTextChip, textChipLp);

        screenshotChip = new CheckBox(ctx);
        screenshotChip.setChecked(false);
        screenshotChip.setText("Screenshot");
        screenshotChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        screenshotChip.setSingleLine(true);
        screenshotChip.setVisibility(View.GONE);
        screenshotChip.setPadding(dp(4), dp(4), dp(10), dp(4));
        LinearLayout.LayoutParams shotChipLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        shotChipLp.setMarginStart(dp(8));
        chipsRow.addView(screenshotChip, shotChipLp);

        // Composer row: EditText + Voice + Send
        LinearLayout composerRow = new LinearLayout(ctx);
        composerRow.setOrientation(LinearLayout.HORIZONTAL);
        composerRow.setGravity(Gravity.BOTTOM);
        LinearLayout.LayoutParams compLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        compLp.topMargin = dp(12);
        sheetCard.addView(composerRow, compLp);

        promptInput = new EditText(ctx);
        promptInput.setHint("Ask Antigravity\u2026");
        promptInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        promptInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        promptInput.setMaxLines(4);
        promptInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
        promptInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        promptInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    handoffToMainActivity(false, true);
                    return true;
                }
                return false;
            }
        });
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f);
        composerRow.addView(promptInput, inputLp);

        voiceButton = createCompactButton(ctx, "Voice");
        voiceButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                handoffToMainActivity(true, false);
            }
        });
        LinearLayout.LayoutParams voiceLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(42));
        voiceLp.setMarginStart(dp(8));
        composerRow.addView(voiceButton, voiceLp);

        sendButton = createCompactButton(ctx, "Send");
        sendButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                handoffToMainActivity(false, true);
            }
        });
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(42));
        sendLp.setMarginStart(dp(6));
        composerRow.addView(sendButton, sendLp);

        applyThemeColors();
        updateCoreStatusPill();
        return root;
    }

    @Override
    public void onShow(Bundle args, int showFlags) {
        super.onShow(args, showFlags);

        if (AssistantRoleHelper.isKeyguardLocked(getContext())) {
            Log.i(TAG, "Blocking assistant overlay on locked keyguard");
            hide();
            return;
        }

        Dialog dialog = getWindow();
        if (dialog != null && dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                            | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        }

        sessionGeneration++;
        handedOff = false;
        capturedContext = null;
        discardPendingScreenshot();

        if (promptInput != null) {
            promptInput.setText("");
        }
        if (screenTextChip != null) {
            screenTextChip.setChecked(false);
            screenTextChip.setText("Screen text");
            screenTextChip.setVisibility(View.GONE);
        }
        if (screenshotChip != null) {
            screenshotChip.setChecked(false);
            screenshotChip.setVisibility(View.GONE);
        }
        if (chipsRow != null) {
            chipsRow.setVisibility(View.GONE);
        }

        if (themeManager != null) {
            themeManager.updateContext(getContext());
        }
        applyThemeColors();

        if (CoreRuntimeState.serverUrl == null) {
            try {
                CoreServiceLauncher.start(getContext());
            } catch (Exception e) {
                Log.w(TAG, "Lazy CoreServiceLauncher.start failed", e);
            }
        }
        updateCoreStatusPill();
        startStatusPolling();
    }

    @Override
    public void onHandleAssist(Bundle data, AssistStructure structure, AssistContent content) {
        super.onHandleAssist(data, structure, content);
        if (AssistantRoleHelper.isKeyguardLocked(getContext())) {
            return;
        }
        final AssistStructureExtractor.ExtractedContext extracted =
                AssistStructureExtractor.extract(structure, content);
        if (extracted == null || extracted.isEmpty()) {
            return;
        }
        final int gen = sessionGeneration;
        uiHandler.post(new Runnable() {
            @Override
            public void run() {
                if (gen != sessionGeneration) {
                    return;
                }
                capturedContext = extracted;
                if (screenTextChip != null) {
                    screenTextChip.setChecked(false);
                    screenTextChip.setText("Screen text (" + extracted.summaryLabel() + ")");
                    screenTextChip.setVisibility(View.VISIBLE);
                }
                if (chipsRow != null) {
                    chipsRow.setVisibility(View.VISIBLE);
                }
            }
        });
    }

    @Override
    public void onHandleScreenshot(Bitmap screenshot) {
        super.onHandleScreenshot(screenshot);
        if (screenshot == null || AssistantRoleHelper.isKeyguardLocked(getContext())) {
            return;
        }
        final Bitmap preparedCopy = prepareBitmapCopy(screenshot);
        if (preparedCopy == null) {
            return;
        }
        final int gen = sessionGeneration;
        final Context ctx = getContext().getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                File outFile = null;
                boolean ok = false;
                try {
                    outFile = AssistantPayloadStore.createScreenshotTempFile(ctx);
                    if (outFile != null) {
                        try (FileOutputStream fos = new FileOutputStream(outFile)) {
                            ok = preparedCopy.compress(Bitmap.CompressFormat.PNG, 90, fos);
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Failed compressing assistant screenshot", e);
                } finally {
                    preparedCopy.recycle();
                }

                if (!ok) {
                    AssistantPayloadStore.deleteQuietly(outFile);
                    return;
                }
                final File finalFile = outFile;
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != sessionGeneration || handedOff) {
                            AssistantPayloadStore.deleteQuietly(finalFile);
                            return;
                        }
                        discardPendingScreenshot();
                        pendingScreenshotFile = finalFile;
                        if (screenshotChip != null) {
                            screenshotChip.setChecked(false);
                            screenshotChip.setVisibility(View.VISIBLE);
                        }
                        if (chipsRow != null) {
                            chipsRow.setVisibility(View.VISIBLE);
                        }
                    }
                });
            }
        }, "AgyAssistScreenshot");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void onHide() {
        stopStatusPolling();
        sessionGeneration++;
        if (!handedOff) {
            discardPendingScreenshot();
        }
        capturedContext = null;
        super.onHide();
    }

    @Override
    public void onDestroy() {
        stopStatusPolling();
        sessionGeneration++;
        if (!handedOff) {
            discardPendingScreenshot();
        }
        capturedContext = null;
        super.onDestroy();
    }

    private void handoffToMainActivity(boolean startVoice, boolean autoSend) {
        String prompt = promptInput != null ? promptInput.getText().toString().trim() : "";
        boolean includeText = screenTextChip != null && screenTextChip.isChecked()
                && capturedContext != null && !capturedContext.isEmpty();
        boolean includeShot = screenshotChip != null && screenshotChip.isChecked()
                && pendingScreenshotFile != null && pendingScreenshotFile.isFile();

        File shotToDeliver = null;
        if (includeShot) {
            shotToDeliver = pendingScreenshotFile;
            pendingScreenshotFile = null;
        } else {
            discardPendingScreenshot();
        }

        String sourcePkg = includeText ? capturedContext.sourcePackage : "";
        String webUrl = includeText ? capturedContext.webUrl : "";
        String screenText = includeText ? capturedContext.screenText : "";

        AssistantPayload payload = new AssistantPayload(
                prompt,
                sourcePkg,
                webUrl,
                screenText,
                shotToDeliver,
                startVoice,
                autoSend && !prompt.isEmpty(),
                System.currentTimeMillis());
        String payloadId = AssistantPayloadStore.put(payload);

        capturedContext = null;
        handedOff = true;

        Intent intent = new Intent(getContext(), MainActivity.class);
        intent.setAction(AssistantContract.ACTION_OPEN_ASSISTANT);
        if (payloadId != null) {
            intent.putExtra(AssistantContract.EXTRA_PAYLOAD_ID, payloadId);
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);

        try {
            startAssistantActivity(intent);
        } catch (Throwable t) {
            Log.w(TAG, "startAssistantActivity failed, falling back to Context.startActivity", t);
            try {
                getContext().startActivity(intent);
            } catch (Throwable inner) {
                Log.w(TAG, "Fallback startActivity failed", inner);
            }
        }
        hide();
    }

    private void startStatusPolling() {
        stopStatusPolling();
        pollingStatus = true;
        uiHandler.postDelayed(statusPollRunnable, STATUS_POLL_MS);
    }

    private void stopStatusPolling() {
        pollingStatus = false;
        uiHandler.removeCallbacks(statusPollRunnable);
    }

    private void updateCoreStatusPill() {
        if (statusPill == null) {
            return;
        }
        boolean dark = themeManager != null && themeManager.isDark();
        if (CoreRuntimeState.serverUrl != null) {
            statusPill.setText("Ready");
            statusPill.setTextColor(dark ? 0xFF4ADE80 : 0xFF15803D);
            statusPill.setBackground(pillDrawable(dark ? 0xFF163322 : 0xFFDCFCE7, dp(10)));
        } else if (CoreRuntimeState.lastError != null && !CoreRuntimeState.restarting) {
            statusPill.setText("Core error");
            statusPill.setTextColor(dark ? 0xFFFCA5A5 : 0xFFB91C1C);
            statusPill.setBackground(pillDrawable(dark ? 0xFF3B1A1A : 0xFFFEE2E2, dp(10)));
        } else {
            statusPill.setText("Starting core\u2026");
            statusPill.setTextColor(dark ? 0xFF93C5FD : 0xFF0369A1);
            statusPill.setBackground(pillDrawable(dark ? 0xFF1A2942 : 0xFFE0F2FE, dp(10)));
        }
    }

    private void applyThemeColors() {
        boolean dark = themeManager == null || themeManager.isDark();
        int cardBg = dark ? 0xFF141416 : 0xFFFFFFFF;
        int surfaceBg = dark ? 0xFF222226 : 0xFFF1F5F9;
        int textPrimary = dark ? 0xFFF1F5F9 : 0xFF0F172A;
        int textMuted = dark ? 0xFF94A3B8 : 0xFF64748B;
        int accentBg = dark ? 0xFF38BDF8 : 0xFF0284C7;
        int accentText = dark ? 0xFF081018 : 0xFFFFFFFF;

        if (sheetCard != null) {
            GradientDrawable sheetBg = new GradientDrawable();
            sheetBg.setShape(GradientDrawable.RECTANGLE);
            sheetBg.setColor(cardBg);
            float r = dp(18);
            sheetBg.setCornerRadii(new float[]{r, r, r, r, 0f, 0f, 0f, 0f});
            sheetCard.setBackground(sheetBg);
        }
        if (titleView != null) {
            titleView.setTextColor(textPrimary);
        }
        if (openAppButton != null) {
            openAppButton.setBackground(pillDrawable(surfaceBg, dp(10)));
            openAppButton.setTextColor(textPrimary);
        }
        if (closeButton != null) {
            closeButton.setBackground(pillDrawable(surfaceBg, dp(10)));
            closeButton.setTextColor(textMuted);
        }
        if (screenTextChip != null) {
            screenTextChip.setBackground(pillDrawable(surfaceBg, dp(10)));
            screenTextChip.setTextColor(textPrimary);
        }
        if (screenshotChip != null) {
            screenshotChip.setBackground(pillDrawable(surfaceBg, dp(10)));
            screenshotChip.setTextColor(textPrimary);
        }
        if (promptInput != null) {
            promptInput.setBackground(pillDrawable(surfaceBg, dp(12)));
            promptInput.setTextColor(textPrimary);
            promptInput.setHintTextColor(textMuted);
        }
        if (voiceButton != null) {
            voiceButton.setBackground(pillDrawable(surfaceBg, dp(12)));
            voiceButton.setTextColor(textPrimary);
        }
        if (sendButton != null) {
            sendButton.setBackground(pillDrawable(accentBg, dp(12)));
            sendButton.setTextColor(accentText);
        }
    }

    private void discardPendingScreenshot() {
        if (pendingScreenshotFile != null) {
            AssistantPayloadStore.deleteQuietly(pendingScreenshotFile);
            pendingScreenshotFile = null;
        }
    }

    private static Bitmap prepareBitmapCopy(Bitmap src) {
        if (src == null || src.isRecycled()) {
            return null;
        }
        try {
            Bitmap working = src;
            boolean created = false;
            if (Build.VERSION.SDK_INT >= 26 && src.getConfig() == Bitmap.Config.HARDWARE) {
                working = src.copy(Bitmap.Config.ARGB_8888, false);
                if (working == null) {
                    return null;
                }
                created = true;
            }
            int w = working.getWidth();
            int h = working.getHeight();
            if (w <= 0 || h <= 0) {
                if (created) {
                    working.recycle();
                }
                return null;
            }
            int maxDim = Math.max(w, h);
            if (maxDim > MAX_SCREENSHOT_EDGE_PX) {
                float scale = (float) MAX_SCREENSHOT_EDGE_PX / (float) maxDim;
                int targetW = Math.max(1, Math.round(w * scale));
                int targetH = Math.max(1, Math.round(h * scale));
                Bitmap scaled = Bitmap.createScaledBitmap(working, targetW, targetH, true);
                if (created && scaled != working) {
                    working.recycle();
                }
                return scaled;
            }
            if (created) {
                return working;
            }
            return working.copy(Bitmap.Config.ARGB_8888, false);
        } catch (Throwable t) {
            Log.w(TAG, "prepareBitmapCopy failed", t);
            return null;
        }
    }

    private Button createCompactButton(Context ctx, String label) {
        Button b = new Button(ctx);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setPadding(dp(12), dp(4), dp(12), dp(4));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setStateListAnimator(null);
        return b;
    }

    private static GradientDrawable pillDrawable(int color, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(color);
        d.setCornerRadius(radiusPx);
        return d;
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value,
                getContext().getResources().getDisplayMetrics()));
    }
}
