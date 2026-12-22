package app.template.extension.gboard;

/** Allows voice typing in incognito / private fields. */
@SuppressWarnings("unused")
public final class IncognitoVoice {
    private IncognitoVoice() {
    }

    /** Hook: Gboard's incognito flag, as voice typing sees it. */
    public static boolean filter(boolean incognito) {
        return false;
    }
}
