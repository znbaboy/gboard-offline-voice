package app.template.extension.gboard;

/**
 * "Punctuation from Speech Services" switch (Voice typing settings, off by default).
 * Off: Gboard punctuates with its own files. On: Speech Services does, with the model in its English pack.
 */
@SuppressWarnings("unused")
public final class SpeechPunctuation {
    private static final String KEY = "mp_voice_speech_punctuation";
    private static volatile Boolean noted;

    private SpeechPunctuation() {
    }

    /** Hook: true = skip Gboard's own automatic punctuation. */
    public static boolean on() {
        return GboardPrefs.getBoolean(KEY, false);
    }

    /** Hook, once per recognition request: ask Speech Services to punctuate? */
    public static boolean request(boolean gboard) {
        boolean on = on();
        if (noted == null || noted != on) {
            noted = on;
            VoiceDiagnostics.note("punctuation from: " + (on ? "Speech Services" : "Gboard"));
        }
        return gboard || on;
    }

    /** Hook: strip punctuation before looking up a voice command ("Clear all." -> "Clear all")? */
    public static boolean strip(boolean gboard) {
        return gboard || on();
    }
}
