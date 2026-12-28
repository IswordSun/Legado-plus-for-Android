// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.util.AtomicFile;
import java.io.*;
import java.util.Iterator;
import java.util.UUID;
import java.util.concurrent.*;
import org.json.JSONObject;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Only this device's ledger is eligible for upload. Peer caches are account-specific. */
final class ReadingStats {
    static final String DOMAIN="reading_stats_v1";
    private static final int LOCAL_LIMIT=8*1024*1024;
    private static final ExecutorService DISK=Executors.newSingleThreadExecutor();
    private static final String LOCAL="reading-local", SAMPLE="reading-samples";

    private static AtomicFile file(Context c,String name) {
        return new AtomicFile(new File(c.getNoBackupFilesDir(),name+".json"));
    }
    private static JSONObject read(AtomicFile file,boolean devices) throws Exception {
        try(FileInputStream input=file.openRead()) {
            long size=input.getChannel().size();
            if(size<=0 || size>LOCAL_LIMIT) throw new IOException("reading stats size");
            byte[] bytes=new byte[(int)size];
            new DataInputStream(input).readFully(bytes);
            return ReadingLedger.parse(UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString(),devices);
        } catch(FileNotFoundException absent) {
            if(file.getBaseFile().exists()) throw absent;
            return devices?new JSONObject():ReadingLedger.empty();
        }
    }
    private static byte[] encode(JSONObject ledger) throws IOException {
        byte[] data=ledger.toString().getBytes(UTF_8);
        if(data.length>LOCAL_LIMIT) throw new IOException("reading stats full");
        return data;
    }
    private static void save(AtomicFile file,byte[] bytes) throws IOException {
        FileOutputStream stream=file.startWrite();
        try {
            stream.write(bytes);
            file.finishWrite(stream);
        } catch(IOException failure) {
            file.failWrite(stream);
            throw failure;
        }
    }

    // Accumulate failed checkpoints in memory until the next save. Never recreate an
    // existing unreadable ledger with a new device id and count its history twice.
    private static final class Pending {
        private final String name;
        private JSONObject delta;
        Pending(String name) { this.name=name; }
        void add(JSONObject interval) throws Exception {
            if(delta==null) delta=interval;
            else ReadingLedger.accumulate(delta,interval);
        }
        JSONObject flush(Context c) throws Exception {
            AtomicFile path=file(c,name);
            JSONObject own=read(path,true);
            if(own.length()>1) throw new IOException("expected single reading device");
            if(delta!=null) {
                String device=own.length()==0?UUID.randomUUID().toString().replace("-",""):own.keys().next();
                JSONObject ledger=own.length()==0?ReadingLedger.empty():own.getJSONObject(device);
                ReadingLedger.accumulate(ledger,delta,true);
                own.put(device,ledger);
                byte[] bytes=own.toString().getBytes(UTF_8);
                if(bytes.length>LOCAL_LIMIT) {
                    // Keep historic global days and all-time book totals. The
                    // phone and Kindle only use per-title dates for the last 30 days.
                    java.time.LocalDate cutoff=java.time.LocalDate.now().minusDays(29);
                    int first=cutoff.getYear()*10000+cutoff.getMonthValue()*100+cutoff.getDayOfMonth();
                    JSONObject rows=ledger.getJSONObject("books");
                    for(Iterator<String> it=rows.keys();it.hasNext();) {
                        JSONObject days=rows.getJSONObject(it.next()).getJSONObject("days");
                        for(Iterator<String> dates=days.keys();dates.hasNext();)
                            if(Integer.parseInt(dates.next())<first) dates.remove();
                    }
                    bytes=encode(own);
                }
                save(path,bytes);
                delta=null;
            }
            return own;
        }
    }
    private static final Pending local=new Pending(LOCAL), samples=new Pending(SAMPLE);

    static void record(Context context,Books.Book book,int day,long seconds) {
        if(seconds<=0 || book==null || book.cloud) return;
        Context app=context.getApplicationContext();
        DISK.execute(()->{
            try {
                Pending target=book.kindle?local:samples;
                String key=book.kindle?CloudShelf.id(book.id):Wire.bindingId("android-local",book.id);
                target.add(ReadingLedger.interval(key,book.title,day,seconds));
                target.flush(app);
            } catch(Exception error) {
                android.util.Log.w("LegadoStats","Checkpoint failed: "+error.getClass().getSimpleName());
            }
        });
    }

    private static String peers(DavAccount account) { return "reading-peers-"+account.id; }

    // Called on a background thread. Ordering this after any queued checkpoints
    // includes the interval ending at onPause, even on a fast return to the shelf.
    static JSONObject combined(Context context) throws Exception {
        Context c=context.getApplicationContext();
        return DISK.submit(()->{
            DavAccount account=DavAccount.get(c);
            JSONObject result=ReadingLedger.empty();
            for(Pending target:new Pending[]{local,samples}) {
                JSONObject own=target.flush(c);
                if(own.length()>0) ReadingLedger.accumulate(result,own.getJSONObject(own.keys().next()));
            }
            if(account.stats && !account.id.isEmpty())
                ReadingLedger.accumulate(result,read(file(c,peers(account)),false));
            return result;
        }).get();
    }

    static void exchange(Context c,DavAccount account,Dav dav) throws Exception {
        JSONObject own=DISK.submit(()->local.flush(c)).get();
        String device=own.length()==0?"":own.keys().next();
        JSONObject mine=own.optJSONObject(device);
        AtomicFile path=file(c,peers(account));
        // Each callback sees the latest ETag. Publish the peer cache only after
        // the conditional write succeeds, never from a losing 412 attempt.
        class Merge implements Dav.Merge {
            byte[] view;
            JSONObject restore;
            public boolean apply(JSONObject remote) throws Exception {
                JSONObject others=ReadingLedger.empty();
                for(Iterator<String> it=remote.keys();it.hasNext();) {
                    String id=it.next();
                    if(!id.equals(device)) ReadingLedger.accumulate(others,remote.getJSONObject(id));
                }
                view=encode(others);
                if(mine==null || mine.getLong("total")==0) return false;
                JSONObject prior=remote.optJSONObject(device);
                if(prior!=null) {
                    long saved=prior.getLong("total"), here=mine.getLong("total");
                    if(saved>here && ReadingLedger.covers(prior,mine)) {
                        restore=prior;
                        return false;
                    }
                    if(!ReadingLedger.covers(mine,prior)) throw new Dav.Problem("本机统计与云端历史不一致，已保留两份记录");
                    if(saved==here) return false;
                }
                remote.put(device,mine);
                return true;
            }
        }
        Merge merge=new Merge();
        dav.sync(DOMAIN,"{}",merge);
        DISK.submit(()->{
            if(merge.restore!=null) {
                // Never overwrite an interval recorded during the network request.
                JSONObject latest=local.flush(c);
                if(!latest.has(device) || latest.getJSONObject(device).getLong("total")!=mine.getLong("total"))
                    throw new IOException("reading statistics changed during restore");
                save(file(c,LOCAL),encode(new JSONObject().put(device,merge.restore)));
            }
            // Do not rewrite the cache on every foreground sync.
            try {
                if(java.util.Arrays.equals(merge.view,encode(read(path,false)))) return null;
            } catch(Exception stale) { /* Replace a damaged cache with the validated remote snapshot. */ }
            save(path,merge.view);
            return null;
        }).get();
    }
}
