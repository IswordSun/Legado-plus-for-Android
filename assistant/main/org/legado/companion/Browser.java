package org.legado.companion;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;

/** No lab input or URL rewriting in the regular app. */
final class Browser {
    static final boolean LAB = false;
    static String testPair(Intent intent) { return null; }
    static String webTarget(String target) { return target; }
    static void openExternal(Activity activity, String target) {
        Intent browser = new Intent(Intent.ACTION_VIEW, Uri.parse(target));
        browser.addCategory(Intent.CATEGORY_BROWSABLE);
        activity.startActivity(browser);
    }
}
