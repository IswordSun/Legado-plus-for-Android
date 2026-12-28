package org.legado.plus;

import android.app.Activity;
import android.content.Intent;

/** Only compiled by --plus-lab. The lab helper also rejects non-loopback QR data. */
final class Entry {
    // Generated rows for legacy group and reading UI tests. No packaged story files.
    static void prepareShelf(HomeActivity home,Books books,android.content.SharedPreferences prefs,
                             java.util.concurrent.Executor io) {
        if(prefs.getBoolean("seeded",false)) return;
        home.load(()->{
            String[] titles={"山野手记","橘子汽水","月球旅店","雨停以前","风过田野","春日邮局"};
            for(int i=titles.length-1;i>=0;i--) {
                String text="第一章 松针落在纸上\n测试段落 "+i+"\n第二章 午后的阴面\n第二段。";
                books.addText("plus-story-"+(i+1),titles[i],"",text);
            }
            prefs.edit().putBoolean("seeded",true).apply();
            return null;
        });
    }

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
