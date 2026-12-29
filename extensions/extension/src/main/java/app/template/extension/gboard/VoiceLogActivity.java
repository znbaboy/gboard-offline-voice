package app.template.extension.gboard;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Bundle;
import android.widget.Toast;

/** Copies the voice typing log to the clipboard and closes. Opened from the voice typing settings. */
public final class VoiceLogActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        try {
            String log = VoiceDiagnostics.dump();
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("Gboard voice typing log", log));
            Toast.makeText(this, "Voice typing log copied", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(this, "Couldn't copy the log", Toast.LENGTH_SHORT).show();
        }
        finish();
    }
}
