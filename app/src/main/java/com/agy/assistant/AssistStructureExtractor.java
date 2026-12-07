package com.agy.assistant;

import android.app.assist.AssistContent;
import android.app.assist.AssistStructure;
import android.content.ComponentName;
import android.net.Uri;
import android.text.InputType;
import android.view.View;

import com.agy.util.SensitiveDataRedactor;

/**
 * Extracts bounded, password-filtered screen context from Android's AssistStructure
 * and AssistContent callbacks.
 */
public final class AssistStructureExtractor {

    private static final int MAX_NODES = 400;
    private static final int MAX_CHARS = 6000;
    private static final int MAX_STRUCTURED_CHARS = 1000;

    private AssistStructureExtractor() {
    }

    public static final class ExtractedContext {
        public final String sourcePackage;
        public final String webUrl;
        public final String structuredData;
        public final String screenText;

        public ExtractedContext(String sourcePackage, String webUrl, String structuredData, String screenText) {
            this.sourcePackage = sourcePackage != null ? sourcePackage : "";
            this.webUrl = webUrl != null ? webUrl : "";
            this.structuredData = structuredData != null ? structuredData : "";
            this.screenText = screenText != null ? screenText : "";
        }

        public boolean isEmpty() {
            return sourcePackage.isEmpty() && webUrl.isEmpty()
                    && structuredData.isEmpty() && screenText.isEmpty();
        }

        public String summaryLabel() {
            if (!webUrl.isEmpty()) {
                try {
                    Uri parsed = Uri.parse(webUrl);
                    String host = parsed.getHost();
                    if (host != null && !host.isEmpty()) {
                        return host;
                    }
                } catch (Exception ignored) {
                }
            }
            if (!sourcePackage.isEmpty()) {
                return sourcePackage;
            }
            return "current screen";
        }
    }

    public static ExtractedContext extract(AssistStructure structure, AssistContent content) {
        String sourcePackage = "";
        String webUrl = "";
        String structuredData = "";
        StringBuilder textBuilder = new StringBuilder();

        if (structure != null) {
            ComponentName comp = structure.getActivityComponent();
            if (comp != null && comp.getPackageName() != null) {
                sourcePackage = comp.getPackageName().trim();
            }
            int[] nodeCounter = new int[]{0};
            String[] lastLine = new String[]{""};
            int winCount = structure.getWindowNodeCount();
            for (int i = 0; i < winCount; i++) {
                if (nodeCounter[0] >= MAX_NODES || textBuilder.length() >= MAX_CHARS) {
                    break;
                }
                AssistStructure.WindowNode windowNode = structure.getWindowNodeAt(i);
                if (windowNode != null) {
                    walkNode(windowNode.getRootViewNode(), textBuilder, nodeCounter, lastLine);
                }
            }
        }

        if (content != null) {
            Uri uri = content.getWebUri();
            if (uri != null) {
                String rawUri = uri.toString().trim();
                String scheme = uri.getScheme();
                if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                    webUrl = SensitiveDataRedactor.safeUrl(rawUri);
                    // Preserve host+path without query/fragment secrets if safeUrl redacted path
                    if (webUrl.endsWith("/<redacted>")) {
                        String host = uri.getHost();
                        String path = uri.getPath();
                        StringBuilder clean = new StringBuilder();
                        clean.append(scheme.toLowerCase()).append("://").append(host != null ? host : "");
                        if (uri.getPort() >= 0) {
                            clean.append(':').append(uri.getPort());
                        }
                        if (path != null && !path.isEmpty()) {
                            clean.append(path);
                        }
                        webUrl = clean.toString();
                    }
                }
            }
            String structured = content.getStructuredData();
            if (structured != null && !structured.trim().isEmpty()) {
                String cleaned = SensitiveDataRedactor.redactLine(structured.trim());
                if (cleaned.length() > MAX_STRUCTURED_CHARS) {
                    cleaned = cleaned.substring(0, MAX_STRUCTURED_CHARS);
                }
                structuredData = cleaned;
            }
        }

        String combinedText = textBuilder.toString().trim();
        if (!structuredData.isEmpty()) {
            if (!combinedText.isEmpty()) {
                combinedText = combinedText + "\n" + structuredData;
            } else {
                combinedText = structuredData;
            }
            if (combinedText.length() > MAX_CHARS) {
                combinedText = combinedText.substring(0, MAX_CHARS);
            }
        }

        return new ExtractedContext(sourcePackage, webUrl, structuredData, combinedText);
    }

    private static void walkNode(
            AssistStructure.ViewNode node,
            StringBuilder out,
            int[] nodeCounter,
            String[] lastLine) {
        if (node == null || nodeCounter[0] >= MAX_NODES || out.length() >= MAX_CHARS) {
            return;
        }
        nodeCounter[0]++;

        if (node.getVisibility() != View.VISIBLE) {
            return;
        }

        if (!isPasswordInput(node.getInputType())) {
            CharSequence text = node.getText();
            if (text == null || text.length() == 0) {
                text = node.getContentDescription();
            }
            if (text != null && text.length() > 0) {
                String normalized = text.toString().replaceAll("\\s+", " ").trim();
                if (!normalized.isEmpty()) {
                    String redacted = SensitiveDataRedactor.redactLine(normalized);
                    if (!redacted.isEmpty() && !redacted.equals(lastLine[0])) {
                        if (out.length() > 0) {
                            out.append('\n');
                        }
                        int remaining = MAX_CHARS - out.length();
                        if (remaining > 0) {
                            if (redacted.length() > remaining) {
                                out.append(redacted, 0, remaining);
                            } else {
                                out.append(redacted);
                            }
                            lastLine[0] = redacted;
                        }
                    }
                }
            }
        }

        int childCount = node.getChildCount();
        for (int i = 0; i < childCount; i++) {
            if (nodeCounter[0] >= MAX_NODES || out.length() >= MAX_CHARS) {
                break;
            }
            walkNode(node.getChildAt(i), out, nodeCounter, lastLine);
        }
    }

    private static boolean isPasswordInput(int inputType) {
        int inputClass = inputType & InputType.TYPE_MASK_CLASS;
        int variation = inputType & InputType.TYPE_MASK_VARIATION;
        if (inputClass == InputType.TYPE_CLASS_TEXT) {
            return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
        }
        if (inputClass == InputType.TYPE_CLASS_NUMBER) {
            return variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD;
        }
        return false;
    }
}
