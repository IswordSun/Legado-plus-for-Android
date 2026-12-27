// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.*;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import org.legado.plus.Books.Book;

/** Per-account shelf projection and the observed revisions of reading positions. */
final class CloudShelf {
    static final String EMPTY="{\"version\":1,\"books\":{}}";
    private final Context context;
    private final Books store;
    private final Dav dav;
    private final SharedPreferences journal;
    private final Map<String,Book> local=new LinkedHashMap<>();
    private final Map<String,String> dirty=new HashMap<>();
    private final Map<String,JSONObject> pending=new HashMap<>();
    private final Map<String,Long> times=new LinkedHashMap<>();
    private final DavAccount account;
    int unresolved, unlocated;

    static SharedPreferences journal(Context context,String account) {
        return context.getSharedPreferences("dav-shelf-"+account,0);
    }
    CloudShelf(Context c,DavAccount account,Dav dav) {
        this.context=c;
        this.account=account;
        this.dav=dav;
        store=new Books(c);
        journal=journal(c,account.id);
        for(Book b:store.list()) if(b.kindle) local.put(Wire.bindingId(b.id),b);
    }
    static String id(String url) {
        return url.startsWith("cloud://") ? url.substring(8) : Wire.bindingId(url);
    }
    static List<Book> visible(Context c,List<Book> books) {
        DavAccount a=DavAccount.get(c);
        if(a.id.isEmpty()) return books;
        SharedPreferences p=journal(c,a.id);
        Set<String> seen=new HashSet<>();
        books.removeIf(b->{
            seen.add(b.id);
            return b.kindle && p.getBoolean("hidden:"+id(b.id),false);
        });
        Map<String,Integer> rank=new HashMap<>();
        try {
            JSONArray rows=new JSONArray(p.getString("shelf","[]"));
            for(int i=0;i<rows.length();i++) {
                JSONArray row=rows.getJSONArray(i);
                String url=row.getString(0);
                rank.put(url,i);
                if(!seen.contains(url) && !p.getBoolean("hidden:"+id(url),false))
                    books.add(Books.cloud(url,row.getString(1),row.getString(2),row.getLong(3)));
            }
        } catch(JSONException invalid) { /* Recreated on the next exchange. */ }
        // Stable order also covers the original Kindle's pre-timestamp entries.
        books.sort(Comparator.comparingInt(b->rank.getOrDefault(b.id,Integer.MAX_VALUE)));
        return books;
    }
    static void membership(Context c,Book b,boolean hidden) {
        if(!b.kindle && !b.cloud) return;
        String account=DavAccount.get(c).id;
        if(account.isEmpty()) return;
        SharedPreferences p=journal(c,account);
        String key=id(b.id);
        synchronized(p) {
            if(p.getBoolean("hidden:"+key,false)==hidden) return;
            p.edit().putLong("edit:"+key,p.getLong("edit:"+key,0)+1).putBoolean("hidden:"+key,hidden).apply();
        }
    }
    // Compare revision first. Removal wins a simultaneous restore, matching sync_edits.rs.
    private void membership() throws Exception {
        dav.sync("shelf_edits_v1","{}",edits->{
            synchronized(journal) {
                SharedPreferences.Editor update=journal.edit();
                for(Iterator<String> it=edits.keys();it.hasNext();) {
                    String id=it.next();
                    JSONObject row=edits.getJSONObject(id);
                    long remote=row.getLong("revision"), prior=journal.getLong("edit:"+id,0);
                    boolean hidden=row.getBoolean("value");
                    if(row.length()!=2 || !(row.get("revision") instanceof Number) || !id.matches("[a-f0-9]{32}") || remote<=0 || remote==Long.MAX_VALUE ||
                        !(row.get("value") instanceof Boolean)) throw new JSONException("edit");
                    if(remote>prior || (remote==prior && hidden))
                        update.putLong("edit:"+id,remote).putBoolean("hidden:"+id,hidden);
                }
                update.apply();
                boolean changed=false;
                for(String key:journal.getAll().keySet()) if(key.startsWith("edit:")) {
                    String id=key.substring(5);
                    long n=journal.getLong(key,0);
                    boolean hidden=journal.getBoolean("hidden:"+id,false);
                    JSONObject row=edits.optJSONObject(id);
                    if(row==null || row.getLong("revision")!=n || row.getBoolean("value")!=hidden) {
                        edits.put(id,new JSONObject().put("revision",n).put("value",hidden));
                        changed=true;
                    }
                }
                return changed;
            }
        });
    }
    private void order() throws Exception {
        dav.sync("shelf_order_v1","{\"books\":[]}",order->{
            if(order.length()!=1) throw new JSONException("order");
            times.clear();
            List<String> ids=new ArrayList<>();
            JSONArray rows=order.getJSONArray("books");
            long last=Long.MAX_VALUE;
            for(int i=0;i<rows.length();i++) {
                JSONObject row=rows.getJSONObject(i);
                String id=row.getString("book");
                long ms=row.getLong("lastOpened");
                if(row.length()!=2 || !id.matches("[a-f0-9]{32}") || times.containsKey(id) || ms<0 || ms>last || ms==Long.MAX_VALUE)
                    throw new JSONException("order");
                last=ms;
                times.put(id,ms);
                ids.add(id);
            }
            boolean changed=false;
            for(String id:local.keySet()) {
                if(journal.getBoolean("hidden:"+id,false)) continue;
                long opened=local.get(id).lastOpened;
                if(!times.containsKey(id)) ids.add(id);
                if(times.getOrDefault(id,-1L)<opened) {
                    times.put(id,opened);
                    changed=true;
                }
            }
            if(!changed) return false;
            ids.sort((a,b)->Long.compare(times.get(b),times.get(a)));
            JSONArray next=new JSONArray();
            for(String id:ids) next.put(new JSONObject().put("book",id).put("lastOpened",times.get(id)));
            order.put("books",next);
            return true;
        });
    }
    private static boolean text(String s,int limit) {
        return s.getBytes(UTF_8).length<limit && s.indexOf(0)<0;
    }
    private static void validate(String id,JSONObject record) throws JSONException {
        JSONObject binding=record.getJSONObject("binding"), pos=record.getJSONObject("positions");
        String url=binding.getString("bookUrl"), source=binding.getString("source"), toc=binding.getString("tocUrl");
        String name=record.getString("name");
        boolean file=source.equals("local-book");
        if(!file && (!source.endsWith(".legado.json") || source.contains("/") || source.contains("\\")))
            throw new JSONException("source");
        if(record.length()!=4 || binding.length()!=3 || !Wire.bindingId(source,url).equals(id) || source.isEmpty() || url.isEmpty() || toc.isEmpty() ||
           !text(source,256) || !text(url,4096) || !text(toc,4096) || name.trim().isEmpty() ||
           !text(name,256) || !text(record.getString("author"),256) || pos.length()>8 ||
           (file && (!url.matches("local://[a-f0-9]{64}") || !url.equals(toc)))) throw new JSONException("book");
        for(Iterator<String> it=pos.keys();it.hasNext();) {
            String rev=it.next();
            JSONObject a=pos.getJSONObject(rev);
            if(a.length()!=(a.has("finishedChapter")?5:4) || !(a.get("offset") instanceof Integer) ||
               !a.getString("document").matches("[0-9a-f]{16}") || a.getLong("offset")<0 ||
               a.getLong("offset")>2097152 || !text(a.getString("context"),97) || !rev.equals(Wire.revision(a)))
                throw new JSONException("anchor");
            for(String field:new String[]{"chapter","finishedChapter"}) {
                if(field.equals("finishedChapter") && !a.has(field)) continue;
                String chapter=a.getString(field);
                if(chapter.isEmpty() || !text(chapter,4096) ||
                    (file && !chapter.matches(url+"/[0-9]+"))) throw new JSONException("chapter");
            }
        }
    }
    private static String caption(String s) {
        String title=s.replace("\0","").trim();
        int end=0, bytes=0;
        while(end<title.length()) {
            int cp=title.codePointAt(end);
            bytes+=cp<128?1:cp<2048?2:cp<65536?3:4;
            if(bytes>=256) break;
            end+=Character.charCount(cp);
        }
        return title.substring(0,end);
    }
    private void snapshot() throws Exception {
        for(String id:local.keySet()) {
            Book b=local.get(id);
            String value=journal.getString("dirty:"+id,null);
            if(value==null || journal.getBoolean("hidden:"+id,false)) continue;
            JSONObject change=new JSONObject(value);
            JSONObject a=change.has("choice") ? change.getJSONObject("choice") :
                store.anchor(b,change.getInt("chapter"),change.getInt("offset"),change.getBoolean("finished"));
            if(a==null) throw new Dav.Problem("本机进度定位失败，已保留待同步记录");
            dirty.put(id,value);
            pending.put(id,a);
        }
    }
    private boolean merge(JSONObject library) throws Exception {
        if(library.length()!=2 || !Integer.valueOf(1).equals(library.get("version"))) throw new JSONException("version");
        JSONObject records=library.getJSONObject("books");
        for(Iterator<String> it=records.keys();it.hasNext();) {
            String id=it.next();
            validate(id,records.getJSONObject(id));
        }
        boolean changed=false;
        for(String id:local.keySet()) {
            if(journal.getBoolean("hidden:"+id,false)) continue;
            Book b=local.get(id);
            if(!records.has(id)) {
                records.put(id,new JSONObject().put("binding",Wire.binding(b.id)).put("name",caption(b.title))
                        .put("author",caption(b.author)).put("positions",new JSONObject()));
                changed=true;
            }
            JSONObject pos=records.getJSONObject(id).getJSONObject("positions");
            if(pending.containsKey(id)) {
                JSONObject change=new JSONObject(dirty.get(id));
                JSONObject next=pending.get(id);
                String rev=Wire.revision(next);
                // Never drop revisions that arrived during an offline edit or CAS retry.
                JSONArray base=change.getJSONArray("base");
                for(int i=0;i<base.length();i++) {
                    String previous=base.getString(i);
                    if(!previous.equals(rev) && pos.remove(previous)!=null) changed=true;
                }
                if(!pos.has(rev)) {
                    if(pos.length()>=8) throw new Dav.Problem("请先在 Kindle 上选择保留的进度");
                    pos.put(rev,next);
                    changed=true;
                }
            }
            validate(id,records.getJSONObject(id));
        }
        return changed;
    }

    private void project(JSONObject records) throws Exception {
        JSONArray shelf=new JSONArray();
        JSONObject conflicts=new JSONObject();
        String latest=null;
        long time=0;
        Set<String> ids=new LinkedHashSet<>(times.keySet());
        for(Iterator<String> it=records.keys();it.hasNext();) ids.add(it.next());
        for(String id:ids) {
            if(!records.has(id)) continue;
            JSONObject record=records.getJSONObject(id),binding=record.getJSONObject("binding");
            JSONObject pos=record.getJSONObject("positions");
            String url="local-book".equals(binding.getString("source")) ? binding.getString("bookUrl") : "cloud://"+id;
            long opened=times.getOrDefault(id,0L);
            shelf.put(new JSONArray().put(url).put(record.getString("name")).put(record.getString("author")).put(opened));
            if(journal.getBoolean("hidden:"+id,false)) continue;
            if(opened>time) { time=opened; latest=url; }
            Book b=local.get(id);
            if(b==null) continue;
            if(pos.length()>1) {
                conflicts.put(id,new JSONObject().put("name",b.title).put("positions",pos));
                unresolved++;
            }
            String single=pos.length()==1 ? pos.keys().next() : null;
            boolean move=single!=null && !single.equals(journal.getString("seen:"+id,null));
            int[] where=move ? store.locate(b,pos.getJSONObject(single)) : null;
            synchronized(Sync.class) {
                if(Sync.active(url) || !Objects.equals(dirty.get(id),journal.getString("dirty:"+id,null))) continue;
                SharedPreferences.Editor update=journal.edit();
                if(where!=null) {
                    store.resume(b,where[0],where[1],where[2],Math.max(b.lastOpened,opened));
                    update.putString("seen:"+id,single);
                } else if(move) {
                    unlocated++;
                    continue;
                } else if(opened>b.lastOpened) store.resume(b,-1,-1,0,opened);
                if(dirty.containsKey(id)) {
                    if(single==null) update.putString("seen:"+id,Wire.revision(pending.get(id)));
                    update.remove("dirty:"+id);
                }
                update.apply();
            }
        }
        journal.edit().putString("shelf",shelf.toString()).putString("conflicts",conflicts.toString()).apply();
        SharedPreferences home=context.getSharedPreferences("home",0);
        if(latest!=null && time>=1000000000000L && time>home.getLong("last-user-open",0))
            home.edit().putString("last",latest).apply();
    }


    // Fast path for opening a book. Do not upload, reconcile unrelated files or overwrite pending edits.
    void resume(Book b) throws Exception {
        String id=Wire.bindingId(b.id);
        if(account.library && !journal.contains("dirty:"+id)) {
            JSONObject library=dav.read("library_v1");
            if(library!=null && library.getInt("version")==1) {
                JSONObject row=library.getJSONObject("books").optJSONObject(id);
                if(row!=null) {
                    validate(id,row);
                    JSONObject pos=row.getJSONObject("positions");
                    if(pos.length()==1) {
                        String rev=pos.keys().next();
                        if(!rev.equals(journal.getString("seen:"+id,null))) {
                            int[] at=store.locate(b,pos.getJSONObject(rev));
                            synchronized(Sync.class) {
                                if(at!=null && !Sync.active(b.id) && !journal.contains("dirty:"+id)) {
                                    store.resume(b,at[0],at[1],at[2],-1);
                                    journal.edit().putString("seen:"+id,rev).apply();
                                }
                            }
                        }
                    }
                }
            }
        }
        if(account.annotations) {
            JSONObject marks=dav.read("annotations_v1");
            if(marks!=null) Marks.merge(context,account.id,marks);
        }
    }

    void exchange() throws Exception {
        Exception failure=null;
        if(account.library) try {
            membership();
            snapshot();
            JSONObject records=dav.sync("library_v1",EMPTY,this::merge).getJSONObject("books");
            try { order(); }
            catch(Exception unavailable) {
                times.clear();
                failure=unavailable;
            }
            project(records);
        } catch(Exception unavailable) { failure=unavailable; }
        if(account.annotations) try {
            dav.sync("annotations_v1",EMPTY,remote->Marks.merge(context,account.id,remote));
        } catch(Exception unavailable) {
            if(failure==null) failure=unavailable;
        }
        if(failure!=null) throw failure;
        if(account.library && account.annotations && unresolved==0 && unlocated==0)
            expirePreviousSession();
    }
    private void expirePreviousSession() throws JSONException {
        // Only expire temporary copies present before cold start. Never remove a book
        // that is being opened, has an outstanding edit or lacks a remote record.
        JSONArray rows=new JSONArray(journal.getString("shelf","[]"));
        Set<String> known=new HashSet<>();
        for(int i=0;i<rows.length();i++) known.add(rows.getJSONArray(i).getString(0));
        for(Map.Entry<String,Book> entry:local.entrySet()) {
            Book b=entry.getValue();
            if(!b.temporary || !known.contains(b.id) || journal.contains("dirty:"+entry.getKey())) continue;
            if(Sync.canExpire(b)) store.expire(b);
        }
    }
    void publish() throws Exception {
        synchronized(PUBLISH_LOCK) { publishOriginals(); }
    }
    private static final Object PUBLISH_LOCK=new Object();
    private void publishOriginals() throws Exception {
        if(account.auto && account.library) for(String id:local.keySet()) {
            DavAccount current=DavAccount.get(context);
            if(!account.id.equals(current.id) || !current.auto || !current.library) return;
            if(journal.getBoolean("hidden:"+id,false) || journal.getBoolean("sent:"+id,false)) continue;
            Book b=local.get(id);
            if(b.temporary) continue;
            java.io.File original=store.original(b);
            if(original!=null) {
                dav.publish(b.id.substring(8),original,b.format);
                journal.edit().putBoolean("sent:"+id,true).apply();
            }
        }
    }
}
