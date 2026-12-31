// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.util.AtomicFile;
import android.widget.Toast;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import static java.nio.charset.StandardCharsets.US_ASCII;

/** Only a rule fingerprint (including its URL) may outlive a search. */
final class SearchScope {
    // A quick exit must not cancel a save or let the next load overtake it.
    static final ThreadPoolExecutor IO=new ThreadPoolExecutor(1,1,30,TimeUnit.SECONDS,
            new LinkedBlockingQueue<>());
    static { IO.allowCoreThreadTimeOut(true); }
    static final String ALL="", INVALID="?";

    private static AtomicFile file(Context app,String account) {
        String owner=account.isEmpty()?"offline":account;
        return new AtomicFile(new File(app.getNoBackupFilesDir(),"search-scope-"+owner));
    }

    static String read(Context app,String account) {
        AtomicFile saved=file(app,account);
        try(DataInputStream in=new DataInputStream(saved.openRead())) {
            byte[] bytes=new byte[64];
            in.readFully(bytes);
            String key=new String(bytes,US_ASCII);
            return in.read()==-1 && key.matches("[a-f0-9]{64}")?key:INVALID;
        } catch(FileNotFoundException e) {
            return saved.getBaseFile().exists()?INVALID:ALL;
        } catch(IOException e) {
            return INVALID;
        }
    }

    static void remember(Context context,String account,String key) {
        Context app=context.getApplicationContext();
        IO.execute(()->{
            AtomicFile saved=file(app,account);
            FileOutputStream stream=null;
            try {
                if(key.isEmpty()) saved.delete();
                else {
                    stream=saved.startWrite();
                    stream.write(key.getBytes(US_ASCII));
                    saved.finishWrite(stream);
                    stream=null;
                }
                if(key.equals(read(app,account))) return;
            } catch(IOException e) {
                if(stream!=null) saved.failWrite(stream);
            }
            new android.os.Handler(app.getMainLooper()).post(()->{
                if(account.equals(DavAccount.get(app).id))
                    Toast.makeText(app,"未能保存搜书范围，本次选择仍有效",Toast.LENGTH_SHORT).show();
            });
        });
    }
}
