package app.template.extension.gboard;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Pronunciation file for Gboard's learning from corrections. The patch puts it in the APK
 * (assets/mp_g2p/en-US.zip); it's unpacked to files/mp_g2p/en-US on first use.
 */
@SuppressWarnings("unused")
public final class VoiceLearning {
    private static volatile String folder;

    private VoiceLearning() {
    }

    /** Hook: folder with the pronunciation files for a language, or null to ask Gboard's downloader. */
    public static String soundsFolder(String language) {
        if (language == null || !language.toLowerCase(java.util.Locale.ROOT).startsWith("en")) return null;
        String f = folder;
        return f != null ? f : unpack();
    }

    private static synchronized String unpack() {
        if (folder != null) return folder;
        try {
            Context c = GboardPrefs.appContext();
            if (c == null) return null;
            File dir = new File(c.getFilesDir(), "mp_g2p/en-US");
            File done = new File(dir, ".done");
            if (!done.isFile()) {
                if (!dir.isDirectory() && !dir.mkdirs()) return null;
                try (InputStream in = c.getAssets().open("mp_g2p/en-US.zip"); ZipInputStream zip = new ZipInputStream(in)) {
                    byte[] buf = new byte[16 * 1024];
                    for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                        if (e.isDirectory()) continue;
                        // Flat archive: only the file name is used.
                        try (FileOutputStream out = new FileOutputStream(new File(dir, new File(e.getName()).getName()))) {
                            for (int n; (n = zip.read(buf)) > 0; ) out.write(buf, 0, n);
                        }
                    }
                }
                if (!done.createNewFile()) return null;
            }
            folder = dir.getAbsolutePath();
            VoiceDiagnostics.note("learning from corrections: ready");
            return folder;
        } catch (Throwable t) {
            VoiceDiagnostics.note("learning from corrections: pronunciation file FAILED: " + t);
            return null;
        }
    }
}
