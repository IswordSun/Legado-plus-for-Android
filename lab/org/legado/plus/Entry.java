package org.legado.plus;

import android.app.Activity;
import android.content.Intent;

/** Only compiled by --plus-lab. The lab helper also rejects non-loopback QR data. */
final class Entry {
    // The emulator fixture never contacts GitHub or a public mirror.
    static java.net.HttpURLConnection updateConnection(java.net.URL url) throws java.io.IOException {
        return (java.net.HttpURLConnection)new java.net.URL("http://127.0.0.1:18927/"+url.getHost()+url.getPath()).openConnection();
    }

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
