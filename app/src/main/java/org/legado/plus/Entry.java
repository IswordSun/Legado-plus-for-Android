package org.legado.plus;

import android.app.Activity;
import android.content.Intent;

/** The production launcher never receives a pairing code from another app. */
final class Entry {
    static final boolean TRANSFER_LOOPBACK = false;

    static java.net.URL sourceEndpoint(java.net.URL url) { return url; }

    static java.net.HttpURLConnection updateConnection(java.net.URL url) throws java.io.IOException {
        return (javax.net.ssl.HttpsURLConnection)url.openConnection();
    }

    static void launch(Activity home, Intent intent) {}

    static void prepareShelf(HomeActivity home,Books books,android.content.SharedPreferences prefs,
                             java.util.concurrent.Executor io) {
        // Only these seven private IDs were allocated by the original installer.
        // Never match names, remove user groups, or generate a cloud deletion.
        String last=prefs.getString("last","");
        android.content.SharedPreferences.Editor edit=prefs.edit().remove("seeded");
        boolean changed=prefs.contains("seeded");
        for(int i=0;i<7;i++) {
            String id="plus-story-"+i;
            if(last.equals(id)) {
                edit.remove("last").remove("last-user-open");
                changed=true;
            }
            if(books.retireBundledText(id,io)) {
                edit.remove("offset:"+id);
                changed=true;
            }
        }
        if(changed) edit.apply();
    }
}
