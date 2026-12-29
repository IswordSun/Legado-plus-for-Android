package org.legado.plus;

import android.app.Application;
import android.os.Build;
import android.webkit.WebView;

public final class PlusApp extends Application {
    @Override public void onCreate() {
        super.onCreate();
        // Reader and assistant must never share a WebView directory.
        if (Build.VERSION.SDK_INT >= 28) {
            if ((getPackageName()+":assistant").equals(getProcessName())) {
                WebView.setDataDirectorySuffix("source_assistant");
            } else if(getPackageName().equals(getProcessName())) {
                WebView.setDataDirectorySuffix("reader_sources");
            } else {
                WebView.disableWebView();
            }
        }
    }
}
