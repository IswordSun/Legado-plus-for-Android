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
    boolean editionsFailed;

    static SharedPreferences journal(Context context,String account) {
        return context.getSharedPreferences("dav-shelf-"+account,0);
    }
    CloudShelf(Context c,DavAccount account,Dav dav) {
        this.context=c;
        this.account=account;
        this.dav=dav;
        store=new Books(c);
        journal=journal(c,account.id);
    }
    private void loadLocal() {
        for(Book b:store.list()) if(b.kindle) local.put(id(b.id),b);
    }
    static String id(String url) {
        return url.startsWith("cloud://") ? url.substring(8) : Wire.bindingId(url);
    }
    static List<Book> visible(Context c,List<Book> books) {
        return available(c,books,true);
    }
    static List<Book> available(Context c,List<Book> books,boolean collapse) {
        DavAccount a=DavAccount.get(c);
        SharedPreferences p=journal(c,a.id);
        if(a.id.isEmpty()) {
            if(collapse) SourceSwitch.project(p,books,null);
            return books;
        }
        Set<String> seen=new HashSet<>();
        books.removeIf(b->{
            seen.add(b.id);
            return b.kindle && p.getBoolean("hidden:"+id(b.id),false);
        });
        Map<String,Integer> rank=new HashMap<>();
        Map<String,JSONArray> projected=new HashMap<>();
        try {
            JSONArray rows=new JSONArray(p.getString("shelf","[]"));
            for(int i=0;i<rows.length();i++) {
                JSONArray row=rows.getJSONArray(i);
                String url=row.getString(0);
                rank.put(url,i);
                if(collapse) projected.put(url,row);
                if(!seen.contains(url) && !p.getBoolean("hidden:"+id(url),false)) {
                    Book cloud=Books.cloud(url,row.getString(1),row.getString(2),row.getLong(3));
                    cloud.cloudState=!a.library && row.optInt(4,0)==3?0:row.optInt(4,0);
                    books.add(cloud);
                }
            }
        } catch(JSONException invalid) { /* Recreated on the next exchange. */ }
        if(!collapse) return books;
        // Even an inactive edition can have a newer, unconfirmed remote position.
        // Show its reading time without acknowledging that position.
        for(Book b:books) {
            JSONArray row=projected.get(b.id);
            b.displayOpened=Math.max(b.lastOpened,row==null?0:row.optLong(3,0));
            // Local progress takes precedence unless the position needs resolving.
            if(a.library && row!=null && row.optInt(4,0)==3) b.cloudState=3;
        }
        SourceSwitch.project(p,books,rank);
        // Keep the most recent rank of all the visible editions.
        books.sort(Comparator.comparingInt(b->rank.getOrDefault(b.groupIdentity==null?b.id:b.groupIdentity,Integer.MAX_VALUE)));
        return books;
    }
    static void membership(Context c,Book b,boolean hidden) throws java.io.IOException {
        if(!b.kindle && !b.cloud) return;
        String account=DavAccount.get(c).id;
        if(account.isEmpty()) return;
        SharedPreferences p=journal(c,account);
        String key=id(b.id);
        synchronized(p) {
            if(p.getBoolean("hidden:"+key,false)==hidden) return;
            long revision=p.getLong("edit:"+key,0);
            if(revision>=Long.MAX_VALUE-1) throw new java.io.IOException("书架同步版本号已达上限");
            SharedPreferences.Editor change=p.edit().putLong("edit:"+key,revision+1).putBoolean("hidden:"+key,hidden);
            // Imports run on a worker. Commit the explicit restore before
            // reporting success, even if the following sync has no network.
            // Otherwise a cold start can hide an already persisted book again.
            if(hidden) change.apply();
            else if(!change.commit()) throw new java.io.IOException("无法保存重新加入书架的记录");
        }
        if(hidden && b.online!=null) OfflineQueue.get(c).remove(b.id);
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
        OfflineQueue.get(context).pruneHidden(account.id);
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
    static boolean text(String s,int limit) {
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
            // A choice queued by older clients has no account or reader snapshot.
            // Never replay it as a new edit. Re-project the server's candidates.
            if(change.has("choice")) {
                synchronized(Sync.class) {
                    if(value.equals(journal.getString("dirty:"+id,null))) journal.edit().remove("dirty:"+id).apply();
                }
                continue;
            }
            JSONObject a;
            try {
                a=store.anchor(b,b.online==null ? change.getInt("chapter") : b.online.index(change.getString("chapterUrl")),
                        change.getInt("offset"),change.getBoolean("finished"));
            } catch(Online.Problem damaged) {
                // The local catalogue is unreadable. Leave this edit in the
                // journal without blocking the exchange for unrelated books.
                if(b.online==null) throw damaged;
                a=null;
            }
            if(a==null && b.online!=null) { unlocated++; continue; }
            if(a==null) throw new Dav.Problem("本机进度定位失败，已保留待同步记录");
            dirty.put(id,value);
            pending.put(id,a);
        }
    }
    static JSONObject records(JSONObject library) throws JSONException {
        if(library.length()!=2 || !Integer.valueOf(1).equals(library.get("version"))) throw new JSONException("version");
        JSONObject records=library.getJSONObject("books");
        for(Iterator<String> it=records.keys();it.hasNext();) {
            String id=it.next();
            validate(id,records.getJSONObject(id));
        }
        return records;
    }

    // Only this book's positions participate. Never create a missing record or
    // upload unrelated offline edits when confirming a selection.
    void choose(ProgressChoice draft,String revision) throws Exception {
        loadLocal();
        draft.check(context);
        JSONObject edits=dav.read("shelf_edits_v1");
        if(edits!=null && edits.has(draft.id)) {
            JSONObject edit=edits.getJSONObject(draft.id);
            if(edit.getBoolean("value") && edit.getLong("revision")>=journal.getLong("edit:"+draft.id,0))
                throw new Dav.Problem("这本书已从云端书架移出，请重新同步");
        }
        JSONObject records=dav.sync("library_v1",EMPTY,library->{
            JSONObject row=records(library).optJSONObject(draft.id);
            draft.check(context);
            // Dav calls this again after a failed conditional PUT.
            if(row==null || !draft.matches(row.getJSONObject("positions"))) return false;
            JSONObject positions=row.getJSONObject("positions");
            row.put("positions",new JSONObject().put(revision,positions.getJSONObject(revision)));
            return true;
        }).getJSONObject("books");
        JSONObject row=records.optJSONObject(draft.id);
        if(row==null) throw new Dav.Problem("云端找不到这本书，请重新同步书架");
        JSONObject positions=row.getJSONObject("positions");
        boolean kept=positions.length()==1 && positions.has(revision);
        draft.check(context);
        // Preserve every other row, its order and the featured book. There
        // is no second DAV write or dependency on annotations or originals.
        JSONArray shelf=new JSONArray(journal.getString("shelf","[]"));
        JSONObject conflicts=ProgressChoice.conflicts(journal);
        conflicts.remove(draft.id);
        for(int i=0;i<shelf.length();i++) {
            JSONArray item=shelf.getJSONArray(i);
            if(item.getString(0).equals(draft.url)) item.put(4,state(positions));
        }
        SharedPreferences.Editor projection=journal.edit().remove("remote:"+draft.id);
        projectBook(draft.id,draft.url,row,positions,0,!kept,kept,conflicts,projection);
        projection.putString("shelf",shelf.toString()).putString("conflicts",conflicts.toString()).apply();
        if(!kept || journal.contains("dirty:"+draft.id)) throw new Dav.Problem(ProgressChoice.STALE);
        Book book=local.get(draft.id);
        if(book!=null && book.online==null && !revision.equals(journal.getString("seen:"+draft.id,null)))
            throw new Dav.Problem("云端选择已保存，本机无法定位，已保留原进度");
    }

    private boolean merge(JSONObject library) throws Exception {
        JSONObject records=records(library);
        boolean changed=false;
        for(String id:local.keySet()) {
            if(journal.getBoolean("hidden:"+id,false)) continue;
            Book b=local.get(id);
            if(!records.has(id)) {
                records.put(id,new JSONObject().put("binding",b.binding()).put("name",caption(b.title))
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

    private static int state(JSONObject pos) throws JSONException {
        if(pos.length()==0) return 0;
        if(pos.length()>1) return 3;
        return pos.getJSONObject(pos.keys().next()).has("finishedChapter")?2:1;
    }

    private void projectBook(String id,String url,JSONObject record,JSONObject pos,long opened,
            boolean inactive,boolean chosen,JSONObject conflicts,SharedPreferences.Editor projection) throws Exception {
        if(url.startsWith("cloud://")) projection.putString("online:"+id,record.toString());
        if(journal.getBoolean("hidden:"+id,false)) return;
        Book b=local.get(id);
        if(pos.length()>1) {
            conflicts.put(id,new JSONObject().put("name",b==null?record.getString("name"):b.title)
                    .put("url",url).put("positions",pos));
            unresolved++;
        }
        String single=pos.length()==1 ? pos.keys().next() : null;
        if(b==null) {
            if(single!=null && !url.startsWith("cloud://"))
                projection.putString("remote:"+id,record.toString());
            return;
        }
        boolean move=single!=null && (chosen || !single.equals(journal.getString("seen:"+id,null)));
        // Leave a peer's new position on an inactive edition unacknowledged
        // until the reader explicitly opens it, even if its text is cached.
        if(inactive && move && !chosen && !pending.containsKey(id)) return;
        int[] where=null;
        if(move) {
            try { where=store.locate(b,pos.getJSONObject(single)); }
            catch(Online.Problem damaged) {
                if(b.online==null) throw damaged;
                // Keep the remote row in the projection for a later repair.
            }
        }
        String trail=where==null?null:ResumeTrail.capture(context,account.id,store,b,pos.getJSONObject(single),where);
        synchronized(Sync.class) {
            if(!Objects.equals(dirty.get(id),journal.getString("dirty:"+id,null))) return;
            SharedPreferences.Editor update=journal.edit();
            if(Sync.active(url)) {
                // A paused reader still displays its previous page. Acknowledge
                // only its own successful upload, never an unseen peer edit.
                if(b.online!=null && pending.containsKey(id))
                    update.putString("seen:"+id,Wire.revision(pending.get(id))).remove("dirty:"+id).apply();
                return;
            }
            if(where!=null) {
                if(!store.resume(b,where[0],where[1],where[2],Math.max(b.lastOpened,opened))) return;
                ResumeTrail.acknowledge(update,id,single,trail);
            } else if(move) {
                // A confirmed resolution can point to an uncached chapter.
                // Release only that exact edit, leaving the position unseen
                // until the reader has downloaded and displayed the target.
                if(b.online!=null && pending.containsKey(id) && single.equals(Wire.revision(pending.get(id))))
                    update.remove("dirty:"+id).apply();
                if(b.online==null || b.online.loadedIndex(pos.getJSONObject(single).getString("chapter"))<0)
                    unlocated++;
                if(b.online!=null && opened>b.lastOpened) store.resume(b,-1,-1,0,opened);
                return;
            } else if(opened>b.lastOpened) store.resume(b,-1,-1,0,opened);
            if(dirty.containsKey(id)) {
                if(single==null) update.putString("seen:"+id,Wire.revision(pending.get(id)));
                update.remove("dirty:"+id);
            }
            update.apply();
        }
    }

    private void project(JSONObject records) throws Exception {
        JSONArray shelf=new JSONArray();
        JSONObject conflicts=new JSONObject();
        // Keep search/shelf redraws cheap. Only resolve the full record when opening that book.
        SharedPreferences.Editor projection=journal.edit();
        for(String key:journal.getAll().keySet()) {
            if(key.startsWith("online:") && !records.has(key.substring(7))) projection.remove(key);
            if(key.startsWith("remote:")) projection.remove(key);
        }
        String latest=null;
        long time=0;
        Set<String> ids=new LinkedHashSet<>(times.keySet());
        for(Iterator<String> it=records.keys();it.hasNext();) ids.add(it.next());
        SourceSwitch.Selection selection=new SourceSwitch.Selection(journal);
        for(String id:ids) {
            if(records.has(id) && !journal.getBoolean("hidden:"+id,false) &&
                    !"local-book".equals(records.getJSONObject(id).getJSONObject("binding").getString("source")))
                selection.include("cloud://"+id);
        }
        for(String id:ids) {
            if(!records.has(id)) continue;
            JSONObject record=records.getJSONObject(id),binding=record.getJSONObject("binding");
            JSONObject pos=record.getJSONObject("positions");
            String url="local-book".equals(binding.getString("source")) ? binding.getString("bookUrl") : "cloud://"+id;
            long opened=times.getOrDefault(id,0L);
            // This fifth field exists only in the phone's local projection.
            // Multiple competing positions must not silently mark a book finished.
            int state=state(pos);
            shelf.put(new JSONArray().put(url).put(record.getString("name")).put(record.getString("author"))
                    .put(opened).put(state));
            String selected=selection.visible(url);
            if(!journal.getBoolean("hidden:"+id,false) && opened>time) { time=opened; latest=selected; }
            projectBook(id,url,record,pos,opened,!selected.equals(url),false,conflicts,projection);
        }
        projection.putString("shelf",shelf.toString()).putString("conflicts",conflicts.toString());
        synchronized(journal) { projection.apply(); }
        SharedPreferences home=context.getSharedPreferences("home",0);
        synchronized(Sync.class) {
            String last=home.getString("last","");
            if(Sync.readingId().isEmpty()) {
                String next=latest!=null && time>=1000000000000L && time>home.getLong("last-user-open",0)
                        ?latest:selection.visible(last);
                if(!next.equals(last)) home.edit().putString("last",next).apply();
            }
        }
    }


    static JSONObject savedBinding(Context c,String account,Book placeholder) throws Online.Problem {
        String key=id(placeholder.id);
        String raw=journal(c,account).getString("online:"+key,null);
        if(raw==null) return null;
        try {
            JSONObject record=new JSONObject(raw);
            validate(key,record);
            return record.getJSONObject("binding");
        } catch(JSONException invalid) { throw new Online.Problem("云端书目信息异常，请重新同步书架"); }
    }

    private JSONObject cachedOnline(String url) throws JSONException {
        String raw=journal.getString("online:"+id(url),null);
        return raw==null?null:new JSONObject(raw);
    }

    static final class OnlinePosition {
        final String account,revision;
        final JSONObject anchor;
        final int chapter;

        OnlinePosition(String account,String revision,JSONObject anchor,int chapter) {
            this.account=account;
            this.revision=revision;
            this.anchor=anchor;
            this.chapter=chapter;
        }

        boolean display(Context context,Books books,Book book,int[] at,String trail) {
            synchronized(Sync.class) {
                OnlinePosition current=pending(context,book);
                if(current==null || !account.equals(current.account) || !revision.equals(current.revision)) return false;
                if(!books.resume(book,at[0],at[1],at[2],-1)) return false;
                ResumeTrail.acknowledge(journal(context,account).edit(),id(book.id),revision,trail).apply();
                return true;
            }
        }
    }

    // Call only with an indexed catalogue. A conflict, a local edit and an
    // anchor from a different catalogue all take precedence over guessing.
    static OnlinePosition pending(Context context,Book book) {
        DavAccount account=DavAccount.get(context);
        if(book.online==null || account.id.isEmpty() || !account.library) return null;
        String key=id(book.id);
        SharedPreferences p=journal(context,account.id);
        if(p.contains("dirty:"+key)) return null;
        String raw=p.getString("online:"+key,null);
        if(raw==null) return null;
        try {
            JSONObject row=new JSONObject(raw);
            validate(key,row);
            JSONObject positions=row.getJSONObject("positions");
            if(positions.length()!=1) return null;
            String revision=positions.keys().next();
            if(revision.equals(p.getString("seen:"+key,null))) return null;
            JSONObject anchor=positions.getJSONObject(revision);
            int chapter=book.online.loadedIndex(anchor.getString("chapter"));
            return chapter<0?null:new OnlinePosition(account.id,revision,anchor,chapter);
        } catch(JSONException invalid) { return null; }
    }

    Book fetchOnline(Book book) throws Exception {
        String id=id(book.id);
        JSONObject row=cachedOnline(book.id);
        if(row==null && account.library) {
            JSONObject library=dav.read("library_v1");
            if(library!=null && library.getInt("version")==1) row=library.getJSONObject("books").optJSONObject(id);
        }
        if(row==null) throw new Dav.Problem("在线书籍信息不完整，请重新同步书架");
        validate(id,row);
        return new Online(context).materialize(book,row.getJSONObject("binding"));
    }

    // Fast path for opening a book. Do not upload, reconcile unrelated files or overwrite pending edits.
    void resume(Book b,boolean fromCloud) throws Exception {
        String id=id(b.id);
        if(account.library && !journal.contains("dirty:"+id)) {
            JSONObject row=null;
            if(account.auto) {
                JSONObject library=dav.read("library_v1");
                if(library!=null && library.getInt("version")==1) row=library.getJSONObject("books").optJSONObject(id);
            } else if(b.online!=null) row=cachedOnline(b.id);
            else if(fromCloud) {
                String raw=journal.getString("remote:"+id,null);
                if(raw!=null) row=new JSONObject(raw);
            }
            if(row!=null) {
                validate(id,row);
                JSONObject pos=row.getJSONObject("positions");
                if(b.online!=null) {
                    // The cached projection also covers a DAV timeout or a manual sync.
                    // The reader revalidates the revision before acknowledging it.
                    journal.edit().putString("online:"+id,row.toString()).apply();
                } else if(pos.length()==1) {
                    String rev=pos.keys().next();
                    if(!rev.equals(journal.getString("seen:"+id,null))) {
                        JSONObject anchor=pos.getJSONObject(rev);
                        int[] at=store.locate(b,anchor);
                        String trail=ResumeTrail.capture(context,account.id,store,b,anchor,at);
                        synchronized(Sync.class) {
                            if(at!=null && !Sync.active(b.id) && !journal.contains("dirty:"+id)) {
                                if(store.resume(b,at[0],at[1],at[2],-1))
                                    ResumeTrail.acknowledge(journal.edit(),id,rev,trail).apply();
                            }
                        }
                    }
                }
            }
        }
    }

    void exchange() throws Exception {
        loadLocal();
        Exception failure=null;
        if(account.library) try {
            EditionSync editions=new EditionSync(journal);
            membership();
            snapshot();
            JSONObject records=dav.sync("library_v1",EMPTY,this::merge).getJSONObject("books");
            try { editions.exchange(dav,records); }
            catch(Exception unavailable) { editionsFailed=true; }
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
    static final Object PUBLISH_LOCK=new Object();
    private void publishOriginals() throws Exception {
        if(account.auto && account.library) for(String id:local.keySet()) {
            DavAccount current=DavAccount.get(context);
            if(!account.id.equals(current.id) || !current.auto || !current.library) return;
            if(journal.getBoolean("hidden:"+id,false) || journal.getBoolean("sent-v2:"+id,false)) continue;
            Book b=local.get(id);
            if(b.temporary || b.online!=null) continue;
            java.io.File original=store.original(b);
            if(original!=null) {
                dav.books.publish(b.id.substring(8),original,b.format,b.title);
                journal.edit().putBoolean("sent-v2:"+id,true).apply();
            }
        }
        if(account.library) dav.books.migrate(context,account);
    }
}
