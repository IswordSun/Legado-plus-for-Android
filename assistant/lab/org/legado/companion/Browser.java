package org.legado.companion;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;

/** The same in-app website UI, restricted to the disposable fixture. */
final class Browser {
    static final boolean LAB = true;
    static String testPair(Intent intent) {
        String input=intent.getStringExtra("labPair");
        intent.removeExtra("labPair");
        return input;
    }
    static String webTarget(String target) {
        Uri u=Uri.parse(target);
        if (!"login.example.invalid".equals(u.getHost()) || u.getPort()<1024)
            throw new SecurityException();
        return u.buildUpon().encodedAuthority("localhost:"+u.getPort()).build().toString();
    }
    static void openExternal(Activity activity, String target) {
        throw new SecurityException();
    }
}
