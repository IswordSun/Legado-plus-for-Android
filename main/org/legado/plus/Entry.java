package org.legado.plus;

import android.app.Activity;
import android.content.Intent;

/** The production launcher never receives a pairing code from another app. */
final class Entry {
    static java.net.HttpURLConnection updateConnection(java.net.URL url) throws java.io.IOException {
        return (javax.net.ssl.HttpsURLConnection)url.openConnection();
    }

    static void launch(Activity home, Intent intent) {}
}
