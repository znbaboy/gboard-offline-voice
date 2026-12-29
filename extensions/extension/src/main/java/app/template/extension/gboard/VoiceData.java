package app.template.extension.gboard;

import android.content.Context;
import android.net.Uri;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.Locale;

/**
 * Gboard's formatter files for advanced voice typing (punctuation, capitalization, spoken punctuation,
 * spoken emoji, corrections). Gboard normally downloads them; the patch puts them in the APK
 * (assets/mp_sd/en) and they are copied to files/smart_dictation_data/en on first use.
 */
@SuppressWarnings("unused")
public final class VoiceData {
    private static final String LANG = "en";
    private static final String[] FILES = {
            "punctuation_model.tflite",
            "capitalization_model.tflite",
            "capitalization_vocab.txt",
            "spoken_punctuation_model.tflite",
            "spoken_punctuation_config.binarypb",
            "spoken_emojis_patterns.binarypb",
            "corrections_query_alternatives.binarypb",
    };
    private static volatile boolean ready;

    private VoiceData() {
    }

    private static boolean known(String name) {
        for (String f : FILES) if (f.equals(name)) return true;
        return false;
    }

    private static synchronized boolean copy(Context c) {
        if (ready) return true;
        try {
            File dir = new File(c.getFilesDir(), "smart_dictation_data/" + LANG);
            if (!dir.isDirectory() && !dir.mkdirs()) return false;
            byte[] buf = new byte[64 * 1024];
            for (String name : FILES) {
                File target = new File(dir, name);
                if (target.isFile() && target.length() > 0) continue;
                File tmp = new File(dir, name + ".part");
                try (InputStream in = c.getAssets().open("mp_sd/" + LANG + "/" + name);
                     FileOutputStream out = new FileOutputStream(tmp)) {
                    for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                }
                if (!tmp.renameTo(target)) return false;
            }
            ready = true;
            VoiceDiagnostics.note("formatter files ready");
            return true;
        } catch (Throwable t) {
            VoiceDiagnostics.note("formatter files FAILED: " + t);
            return false;
        }
    }

    /** Hook: is the file with this id ("en_punctuation_model.tflite") one of the bundled ones? */
    public static boolean available(String fileId) {
        try {
            if (fileId == null || !fileId.startsWith(LANG + "_")) return false;
            Context c = GboardPrefs.appContext();
            return c != null && known(fileId.substring(LANG.length() + 1)) && copy(c);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Hook: where a bundled file is, or null to ask Gboard's own download manager. */
    public static Uri uri(Locale locale, String name) {
        try {
            if (locale == null || !LANG.equals(locale.getLanguage()) || !known(name)) return null;
            Context c = GboardPrefs.appContext();
            if (c == null || !copy(c)) return null;
            // Gboard's storage library opens android://<package>/files/<path>.
            return new Uri.Builder().scheme("android").authority(c.getPackageName())
                    .appendPath("files").appendPath("smart_dictation_data").appendPath(LANG)
                    .appendPath(name).build();
        } catch (Throwable t) {
            return null;
        }
    }

    /** Hook: Speech Services has English offline as en-US only, so every English variant uses it. */
    public static Locale sbgLocale(Locale locale) {
        if (locale != null && "en".equals(locale.getLanguage()) && !"US".equals(locale.getCountry())) {
            return Locale.US;
        }
        return locale;
    }
}
