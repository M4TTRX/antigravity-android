package com.agy.runtime;

import android.content.Context;
import android.util.Log;

import com.agy.util.AtomicFileWriter;
import com.agy.util.IoUtil;
import com.agy.util.Sha256;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.Charset;

/**
 * Materializes a fully-onboarded state before the core starts, so the Welcome
 * wizard is skipped. Idempotent and non-destructive: preserves user edits to
 * {@code AGENTS.md} while updating untouched defaults when the bundled seed changes.
 */
public final class OnboardingSeeder {

    private static final String TAG = "OnboardingSeeder";

    private OnboardingSeeder() {
    }

    public static void seed(Context appContext, File appData, File projects) {
        try {
            if (!appData.exists() && !appData.mkdirs()) {
                Log.w(TAG, "cannot create " + appData);
                return;
            }
            seedStateFile(appContext, "jetski_state.pbtxt", new File(appData, "jetski_state.pbtxt"));
            seedStateFile(appContext, "antigravity_state.pbtxt",
                    new File(appData, "antigravity_state.pbtxt"));

            // Seed default agent rules (AGENTS.md) into ~/.gemini/config/AGENTS.md.
            // Uses a content-hash stamp (<version>:<sha256>) so untouched defaults update
            // whenever the bundled seed changes while user-edited AGENTS.md files stay intact.
            File configDir = projects.getParentFile();
            if (configDir != null && (configDir.isDirectory() || configDir.mkdirs())) {
                seedVersionedFile(appContext, "AGENTS.md",
                        new File(configDir, "AGENTS.md"),
                        new File(configDir, ".agents_seed_version"));
            }

            // The project store resolves its projects here; without the
            // pseudo-project file it logs project_store_get_file_missing.
            if (!projects.exists() && !projects.mkdirs()) {
                Log.w(TAG, "cannot create " + projects);
                return;
            }
            File outside = new File(projects, "outside-of-project.json");
            if (!outside.isFile()) {
                AtomicFileWriter.writeText(outside, "{}\n");
            }

            // Seed ~/.profile and ~/.bashrc into $HOME (getFilesDir()) if missing or empty
            File homeDir = appContext.getFilesDir();
            File profile = new File(homeDir, ".profile");
            if (!profile.isFile() || profile.length() == 0) {
                String profileContent = "# Antigravity Shell Profile\n"
                        + "if [ -n \"$PREFIX\" ] && [ -f \"$PREFIX/etc/profile\" ]; then\n"
                        + "    . \"$PREFIX/etc/profile\"\n"
                        + "elif [ -f \"$HOME/usr/etc/profile\" ]; then\n"
                        + "    . \"$HOME/usr/etc/profile\"\n"
                        + "fi\n"
                        + "if [ -f \"$HOME/.bashrc\" ]; then\n"
                        + "    . \"$HOME/.bashrc\"\n"
                        + "fi\n";
                AtomicFileWriter.writeText(profile, profileContent);
            }

            File bashrc = new File(homeDir, ".bashrc");
            if (!bashrc.isFile() || bashrc.length() == 0) {
                String bashrcContent = "# Antigravity Interactive Bash Config\n"
                        + "if [ -n \"$PREFIX\" ] && [ -f \"$PREFIX/etc/bash.bashrc\" ]; then\n"
                        + "    . \"$PREFIX/etc/bash.bashrc\"\n"
                        + "elif [ -f \"$HOME/usr/etc/bash.bashrc\" ]; then\n"
                        + "    . \"$HOME/usr/etc/bash.bashrc\"\n"
                        + "fi\n";
                AtomicFileWriter.writeText(bashrc, bashrcContent);
            }
        } catch (Exception e) {
            Log.w(TAG, "onboarding seed failed (continuing): " + e.getMessage());
        }
    }

    private static void seedVersionedFile(Context appContext, String assetName, File target, File stamp)
            throws Exception {
        byte[] assetBytes;
        try (InputStream in = appContext.getAssets().open(
                RuntimePaths.SEED_ASSET + "/" + assetName)) {
            assetBytes = IoUtil.readAllBytes(in);
        }
        String assetContent = new String(assetBytes, Charset.forName("UTF-8"));
        String assetHash = Sha256.of(new ByteArrayInputStream(assetBytes));
        String currentVersion = String.valueOf(com.agy.BuildConfig.APP_VERSION_CODE);
        String newStamp = currentVersion + ":" + assetHash;
        String lastSeededHash = parseSeededHash(stamp);
        File defaultCopy = new File(target.getParentFile(), target.getName() + ".default");

        if (!target.isFile() || target.length() == 0) {
            AtomicFileWriter.writeText(target, assetContent);
            IoUtil.deleteQuietly(defaultCopy);
            AtomicFileWriter.writeText(stamp, newStamp + "\n");
            Log.i(TAG, "seeded missing default (" + currentVersion + "): " + target);
            return;
        }

        String targetHash = Sha256.of(target);
        if (targetHash.equals(assetHash)) {
            IoUtil.deleteQuietly(defaultCopy);
            if (!assetHash.equals(lastSeededHash)) {
                AtomicFileWriter.writeText(stamp, newStamp + "\n");
            }
            Log.i(TAG, "versioned seed up to date (" + currentVersion + "): " + target);
            return;
        }

        if (!lastSeededHash.isEmpty() && targetHash.equals(lastSeededHash)) {
            AtomicFileWriter.writeText(target, assetContent);
            IoUtil.deleteQuietly(defaultCopy);
            AtomicFileWriter.writeText(stamp, newStamp + "\n");
            Log.i(TAG, "updated untouched seed (" + currentVersion + "): " + target);
            return;
        }

        // User customized AGENTS.md (or legacy install without a recorded seed hash):
        // preserve target untouched and expose the latest bundled default alongside it.
        if (!defaultCopy.isFile() || !assetHash.equals(Sha256.of(defaultCopy))) {
            AtomicFileWriter.writeText(defaultCopy, assetContent);
        }
        Log.i(TAG, "preserved customized " + target.getName()
                + "; wrote latest default to " + defaultCopy.getName());
    }

    private static String parseSeededHash(File stamp) {
        if (!stamp.isFile()) {
            return "";
        }
        try (FileInputStream fis = new FileInputStream(stamp)) {
            String raw = IoUtil.readAll(fis, "UTF-8").trim();
            int colon = raw.indexOf(':');
            return colon >= 0 ? raw.substring(colon + 1).trim() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private static void seedStateFile(Context appContext, String assetName, File target)
            throws Exception {
        if (target.isFile() && target.length() > 0) {
            Log.i(TAG, "state present; left untouched: " + target);
            return;
        }
        try (InputStream in = appContext.getAssets().open(
                RuntimePaths.SEED_ASSET + "/" + assetName)) {
            String content = com.agy.util.IoUtil.readAll(in, "UTF-8");
            AtomicFileWriter.writeText(target, content);
        }
        Log.i(TAG, "seeded onboarding state (was missing): " + target);
    }
}
