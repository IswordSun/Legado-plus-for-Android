package org.legado.plus;

import android.app.Activity;
import android.content.Intent;

/** Only compiled by --plus-lab. The lab helper also rejects non-loopback QR data. */
final class Entry {
    static void launch(Activity home, Intent intent) {
        DavReplay.launch(home);
        String code = intent.getStringExtra("labPair");
        intent.removeExtra("labPair");
        if (code != null && code.startsWith("http://127.0.0.1:") && code.length() <= 128) {
            home.startActivity(new Intent(home, org.legado.companion.MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP).putExtra("labPair", code));
        }
    }
}
