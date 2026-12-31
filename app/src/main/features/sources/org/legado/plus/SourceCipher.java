// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import static java.nio.charset.StandardCharsets.UTF_8;

/** AndroidKeyStore wraps each local record. The caller binds it to its
 * purpose and to the account/source revision with authenticated data. */
final class SourceCipher {
    private static final String KEY="org.legado.plus.source.form.v1";
    private static synchronized SecretKey key(boolean create) throws Exception {
        KeyStore store=KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey secret=(SecretKey)store.getKey(KEY,null);
        if(secret!=null || !create) return secret;
        KeyGenerator generator=KeyGenerator.getInstance("AES","AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    static String seal(String ownerKey,byte[] data) throws Exception {
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,key(true));
        cipher.updateAAD(ownerKey.getBytes(UTF_8));
        return Base64.encodeToString(cipher.getIV(),Base64.NO_WRAP)+"."+
                Base64.encodeToString(cipher.doFinal(data),Base64.NO_WRAP);
    }

    static byte[] open(String ownerKey,String text) throws Exception {
        int split=text.indexOf('.');
        byte[] iv=Base64.decode(text.substring(0,split),Base64.NO_WRAP);
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,key(false),new GCMParameterSpec(128,iv));
        cipher.updateAAD(ownerKey.getBytes(UTF_8));
        return cipher.doFinal(Base64.decode(text.substring(split+1),Base64.NO_WRAP));
    }
}
