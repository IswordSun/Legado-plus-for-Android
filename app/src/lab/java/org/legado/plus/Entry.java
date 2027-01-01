package org.legado.plus;

import android.app.Activity;
import android.content.Intent;

/** Only compiled by --plus-lab. The lab helper also rejects non-loopback QR data. */
final class Entry {
    static final boolean TRANSFER_LOOPBACK = true;

    // Optional loopback fixtures for imported multi-origin reading profiles.
    // The test supplies exact hostnames in the disposable lab app's private directory.
    private static volatile java.util.Set<String> readingHosts=java.util.Collections.emptySet();

    // Preserve the source URL for the parser while exercising the real request
    // path against generated pages. The lab network gate still requires loopback.
    static java.net.URL sourceEndpoint(java.net.URL url) throws java.io.IOException {
        if(("m.jjwxc.net".equals(url.getHost()) || "www.jjwxc.net".equals(url.getHost())
                || "i9-static.jjwxc.net".equals(url.getHost()))
                && "https".equals(url.getProtocol()) && url.getPort()==-1)
            return new java.net.URL("http://127.0.0.1:18937/"+url.getHost()+url.getFile());
        if(readingHosts.contains(url.getHost()) && "https".equals(url.getProtocol()) &&
                url.getPort()==-1 && url.getUserInfo()==null)
            return new java.net.URL("http://127.0.0.1:18938/"+url.getHost()+url.getFile());
        return url;
    }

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
        java.io.File hosts=new java.io.File(home.getFilesDir(),"public-reading-hosts");
        readingHosts=java.util.Collections.emptySet();
        if(hosts.isFile() && hosts.length()<=4096) {
            try {
                java.util.Set<String> valid=new java.util.HashSet<>();
                for(String line:java.nio.file.Files.readAllLines(hosts.toPath()))
                    if(line.matches("[a-z0-9.-]{1,253}")) valid.add(line);
                readingHosts=valid;
            } catch(java.io.IOException ignored) { /* network gate still requires loopback */ }
        }
        DavReplay.launch(home);
        String code = intent.getStringExtra("labPair");
        intent.removeExtra("labPair");
        String selected=intent.getStringExtra("labSource");
        intent.removeExtra("labSource");
        if (code != null && code.startsWith("http://127.0.0.1:") && code.length() <= 128) {
            Intent target=new Intent(home, org.legado.companion.MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP).putExtra("labPair", code);
            if(selected==null) home.startActivity(target);
            else home.startActivityForResult(target.setAction("org.legado.plus.SOURCE_LOGIN")
                    .putExtra("sourceCaption",selected).putExtra("loginHost",""),42);
        }
    }
}
