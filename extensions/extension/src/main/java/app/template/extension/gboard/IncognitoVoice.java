package app.template.extension.gboard;

/** "Voice typing in incognito" switch. */
@SuppressWarnings("unused")
public final class IncognitoVoice {
    static final String KEY = "mp_voice_incognito";

    private IncognitoVoice() {
    }

    /** Hook: Gboard's incognito flag, as voice typing sees it. */
    public static boolean filter(boolean incognito) {
        return incognito && !GboardPrefs.getBoolean(KEY, false);
    }
}
