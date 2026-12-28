// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.net.URI;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Only the WebDAV password goes through this key. No browser data is used. */
final class DavAccount {
    private static final String KEY = "plus-dav-v1";
    final String url, user, id;
    final boolean auto, library, annotations, stats, groups, sources;
    final String sealed, iv;

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("dav",0); }

    private DavAccount(SharedPreferences p) {
        url = p.getString("url","");
        user = p.getString("user","");
        id = p.getString("id","");
        sealed = p.getString("sealed","");
        iv = p.getString("iv","");
        auto = p.getBoolean("auto",true);
        library = p.getBoolean("library",true);
        annotations = p.getBoolean("annotations",true);
        stats = p.getBoolean("stats",id.isEmpty());
        groups = p.getBoolean("groups",id.isEmpty());
        sources = p.getBoolean("sources",false);
    }
    static synchronized void clear(Context c) { prefs(c).edit().clear().apply(); }
    static synchronized DavAccount get(Context c) { return new DavAccount(prefs(c)); }
    static String normalize(String raw) {
        String s = raw.trim();
        URI u = URI.create(s);
        String host = u.getHost();
        if (host == null || u.getRawUserInfo()!=null || u.getRawQuery()!=null || u.getRawFragment()!=null ||
            u.getPort()>65535 || u.getPort()==0 || u.normalize().getRawPath().contains("..") ||
            !(s.startsWith("https://") || (s.startsWith("http://") && privateHost(host))))
            throw new IllegalArgumentException();
        String url = u.normalize().toASCIIString();
        return url.endsWith("/") ? url : url+"/";
    }
    private static boolean privateHost(String host) {
        if (host.equals("127.0.0.1")) return true;
        if (!host.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) return false;
        for (String part:host.split("\\.")) if (Integer.parseInt(part)>255 ||
                !Integer.toString(Integer.parseInt(part)).equals(part)) return false;
        return host.startsWith("10.") || host.startsWith("192.168.") || host.matches("172\\.(1[6-9]|2[0-9]|3[01])\\..*");
    }
    private static SecretKey key(boolean create) throws Exception {
        KeyStore store=KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey key=(SecretKey)store.getKey(KEY,null);
        if (key!=null || !create) return key;
        KeyGenerator generator=KeyGenerator.getInstance("AES","AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    static void save(Context c,String raw,String username,String password,boolean auto,boolean library,boolean annotations,boolean stats,boolean groups,boolean sources) throws Exception {
        String url=normalize(raw), user=username.trim();
        if (user.isEmpty() || user.contains(":") || user.contains("\n") || user.contains("\r"))
            throw new IllegalArgumentException();
        String id=Wire.digest(url+"\n"+user);
        DavAccount old=get(c);
        SharedPreferences.Editor change=prefs(c).edit();
        if (!password.isEmpty()) {
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,key(true));
            cipher.updateAAD(id.getBytes(UTF_8));
            change.putString("sealed",Base64.encodeToString(cipher.doFinal(password.getBytes(UTF_8)),Base64.NO_WRAP))
                    .putString("iv",Base64.encodeToString(cipher.getIV(),Base64.NO_WRAP));
        } else if (!old.id.equals(id)) throw new IllegalArgumentException();
        synchronized (DavAccount.class) {
            change.putString("url",url).putString("user",user).putString("id",id)
                    .putBoolean("auto",auto).putBoolean("library",library).putBoolean("annotations",annotations)
                    .putBoolean("stats",stats).putBoolean("groups",groups).putBoolean("sources",sources).remove("status").apply();
        }
    }
    String authorization() throws Exception {
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,key(false),new GCMParameterSpec(128,Base64.decode(iv,0)));
        cipher.updateAAD(id.getBytes(UTF_8));
        return basic(user,new String(cipher.doFinal(Base64.decode(sealed,0)),UTF_8));
    }
    static String basic(String user,String secret) {
        return "Basic "+Base64.encodeToString((user+":"+secret).getBytes(UTF_8),Base64.NO_WRAP);
    }
}
