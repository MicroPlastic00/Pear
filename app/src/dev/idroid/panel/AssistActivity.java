// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * Android's assistant gesture (holding the power button, a corner swipe) and the launcher's
 * shortcut, once the user makes Pear the digital assistant app: iOS's task to the front with
 * Pear Assistant listening. Nothing of its own is shown.
 */
public final class AssistActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        startActivity(new Intent(this, MainActivity.class).setAction(PearAssistant.ACTION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
        overridePendingTransition(0, 0);
    }
}
