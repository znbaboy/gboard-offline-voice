package app.template.extension.gboard;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.Uri;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.Locale;

/**
 * Advanced voice typing's formatter files (punctuation, capitalization, spoken punctuation, emojis,
 * corrections). The patch puts them in the APK (assets/mp_sd/en); on first use they are copied to
 * files/smart_dictation_data/en and handed to Gboard from there.
 */
@SuppressWarnings("unused")
public final class SmartDictationData {
    private static final String LANG = "en";
    private static final String ASSET_DIR = "mp_sd/" + LANG + "/";
    static final String[] FILES = {
            "punctuation_model.tflite",
            "capitalization_model.tflite",
            "capitalization_vocab.txt",
            "spoken_punctuation_model.tflite",
            "spoken_punctuation_config.binarypb",
            "spoken_emojis_patterns.binarypb",
            "corrections_query_alternatives.binarypb",
    };
    private static volatile boolean extracted;

    private SmartDictationData() {
    }

    @SuppressLint({"PrivateApi", "DiscouragedPrivateApi"})
    static Context appContext() {
        try {
            return (Context) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static File dir(Context c) {
        return new File(c.getFilesDir(), "smart_dictation_data/" + LANG);
    }

    private static synchronized boolean extract(Context c) {
        if (extracted) return true;
        try {
            File dir = dir(c);
            if (!dir.isDirectory() && !dir.mkdirs()) return false;
            for (String name : FILES) {
                File target = new File(dir, name);
                if (target.isFile() && target.length() > 0) continue; // written atomically below
                try (InputStream in = c.getAssets().open(ASSET_DIR + name)) {
                    File tmp = new File(dir, name + ".part");
                    try (FileOutputStream out = new FileOutputStream(tmp)) {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                    if (!tmp.renameTo(target)) return false;
                }
            }
            extracted = true;
            VoiceDiagnostics.note("formatter files ready");
            return true;
        } catch (Throwable t) {
            VoiceDiagnostics.note("formatter files FAILED: " + t);
            return false;
        }
    }

    private static boolean known(String name) {
        for (String f : FILES) if (f.equals(name)) return true;
        return false;
    }

    /** Hook: Gboard's download manager lacks {@code fileId} ("en_punctuation_model.tflite"). */
    public static boolean manualFileAvailable(String fileId) {
        DictationJni.ensure();
        try {
            if (fileId == null || !fileId.startsWith(LANG + "_")) return false;
            Context c = appContext();
            return c != null && known(fileId.substring(LANG.length() + 1)) && extract(c);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Hook: location of data file {@code name} for {@code locale}, or null to ask the download manager. */
    public static Uri manualFileUri(Locale locale, String name) {
        DictationJni.ensure();
        try {
            if (locale == null || !LANG.equals(locale.getLanguage()) || !known(name)) return null;
            Context c = appContext();
            if (c == null || !extract(c)) return null;
            // Gboard's storage library (MobStore) only opens its "android" scheme:
            // android://<package>/files/<path> = getFilesDir()/<path>.
            return new Uri.Builder().scheme("android").authority(c.getPackageName())
                    .appendPath("files").appendPath("smart_dictation_data").appendPath(LANG)
                    .appendPath(name).build();
        } catch (Throwable t) {
            return null;
        }
    }
}
