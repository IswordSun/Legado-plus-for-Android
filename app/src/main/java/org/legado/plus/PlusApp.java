package org.legado.plus;

import android.app.Application;
import android.os.Build;
import android.webkit.WebView;

public final class PlusApp extends Application {
    @Override public void onCreate() {
        super.onCreate();
        // Only the assistant creates WebViews. On API 26–27 it owns the default directory.
        if (Build.VERSION.SDK_INT >= 28) {
            if ((getPackageName()+":assistant").equals(getProcessName())) {
                WebView.setDataDirectorySuffix("source_assistant");
            } else {
                WebView.disableWebView();
            }
        }
    }
}
