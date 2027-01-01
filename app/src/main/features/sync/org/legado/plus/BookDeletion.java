// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.util.*;
import org.json.*;
import org.legado.plus.Books.Book;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Permanent deletion is distinct from an archive edit. The V2 ledger only
 * contains binding ids and generations. Only a locally confirmed, account-
 * scoped outbox entry may issue a conditional DELETE for an original. */
final class BookDeletion {
    private static final String PATH=DavLayout.SYNC+"deletions.json";
    private static final String QUEUE="delete-pending:", APPLIED="deleted:";
    private static final long MAX=9_007_199_254_740_991L;
    private final Context app;
    private final String account;
    private final SharedPreferences journal;

    BookDeletion(Context c,String account) {
        this.app=c.getApplicationContext();
        this.account=account;
        journal=CloudShelf.journal(app,account);
    }

    boolean hasPending() {
        for(String key:journal.getAll().keySet()) if(key.startsWith(QUEUE)) return true;
        return false;
    }

    private void current() throws Dav.Problem {
        if(!account.equals(DavAccount.get(app).id)) throw new Dav.Problem("同步账号已切换，请重新选择");
    }
    private static void save(SharedPreferences.Editor change) throws IOException {
        if(!change.commit()) throw new IOException("未能保存删除记录");
    }
    private static long revision(Object n) throws JSONException {
        if((n instanceof Long || n instanceof Integer) && ((Number)n).longValue()>0 && ((Number)n).longValue()<=MAX)
            return ((Number)n).longValue();
        throw new JSONException("invalid deletion revision");
    }
    private Map<String,Long> queued() throws JSONException {
        Map<String,Long> result=new HashMap<>();
        for(var row:journal.getAll().entrySet()) if(row.getKey().startsWith(QUEUE)) {
            String id=row.getKey().substring(QUEUE.length());
            if(!GroupData.id(id)) throw new JSONException("invalid book id");
            result.put(id,revision(row.getValue()));
        }
        return result;
    }
    // Capture the selected edition group, never infer a relation by title.
    static Set<String> family(SharedPreferences p,String url) {
        Set<String> urls=new LinkedHashSet<>();
        urls.add(url);
        String root=p.getString("edition:"+url,null);
        if(url.startsWith("cloud://") && root!=null) for(var row:p.getAll().entrySet()) {
            if(row.getKey().startsWith("edition:cloud://") && root.equals(row.getValue()))
                urls.add(row.getKey().substring("edition:".length()));
        }
        return urls;
    }

    void confirm(Book selected,Set<String> urls) throws Exception {
        current();
        Book live=null;
        for(Book b:CloudShelf.visible(app,new Books(app).list()))
            if(selected.id.equals(b.id)) { live=b; break; }
        if(live==null || !selected.title.equals(live.title) || !urls.equals(family(journal,selected.id)))
            throw new Dav.Problem("书架已更新，请重新选择");
        if(!live.kindle && !live.cloud) {
            ShelfGroups.forget(app,account,Collections.singleton(GroupData.PRIVATE+Wire.bindingId("android-local",live.id)));
            new Books(app).purge(live.id);
            return;
        }
        Map<String,Long> targets=new HashMap<>();
        for(String url:urls) {
            if(Sync.active(url)) throw new Dav.Problem("请先关闭正在阅读的书籍");
            String id=CloudShelf.id(url);
            if(!GroupData.id(id)) throw new JSONException("invalid book");
            // A generation is compared only for this binding. Future imports
            // increment the same membership clock even on a clock-skewed device.
            long prior=Math.max(journal.getLong("edit:"+id,0),journal.getLong(APPLIED+id,0));
            if(prior>=MAX-1) throw new Dav.Problem("书籍同步版本号已达上限");
            targets.put(id,Math.max(System.currentTimeMillis(),prior+1));
        }
        if(!account.isEmpty()) {
            SharedPreferences.Editor pending=journal.edit();
            targets.forEach((id,rev)->pending.putLong(QUEUE+id,rev));
            save(pending);
        }
        apply(targets,urls);
    }

    private void apply(Map<String,Long> incoming,Set<String> explicit) throws Exception {
        current();
        Map<String,Long> fresh=new HashMap<>();
        for(var row:incoming.entrySet()) {
            String id=row.getKey();
            if(journal.getLong(APPLIED+id,0)<row.getValue() && journal.getLong("edit:"+id,0)<=row.getValue())
                fresh.put(id,row.getValue());
        }
        if(fresh.isEmpty()) return;
        Books store=new Books(app);
        Set<String> urls=new LinkedHashSet<>(explicit);
        for(Book book:store.list()) if(book.kindle && fresh.containsKey(CloudShelf.id(book.id))) urls.add(book.id);
        JSONArray prior=new JSONArray(journal.getString("shelf","[]")), next=new JSONArray();
        for(int i=0;i<prior.length();i++) {
            JSONArray row=prior.getJSONArray(i);
            String url=row.getString(0);
            if(fresh.containsKey(CloudShelf.id(url))) urls.add(url);
            else next.put(row);
        }
        // A cloud-only row can outlive its projection (eviction or archive).
        for(String url:Marks.store(app).getAll().keySet())
            if((url.startsWith("local://") || url.startsWith("cloud://")) && fresh.containsKey(CloudShelf.id(url)))
                urls.add(url);
        for(String id:fresh.keySet()) if(journal.contains("edition:cloud://"+id)) urls.add("cloud://"+id);
        for(String url:urls) if(Sync.active(url)) throw new Dav.Problem("请退出阅读后再同步删除");
        JSONObject conflicts=new JSONObject(journal.getString("conflicts","{}"));
        ShelfGroups.forget(app,account,fresh.keySet());
        SharedPreferences.Editor edit=journal.edit();
        for(String url:urls) {
            current();
            store.purge(url);
            CloudCovers.forget(app,account,url,CloudShelf.id(url));
            String root=journal.getString("edition:"+url,null);
            if(root!=null) edit.remove("edition:"+url).remove("chosen:"+root).remove(EditionSync.REV+root);
        }
        for(var row:fresh.entrySet()) {
            String id=row.getKey();
            long rev=row.getValue();
            conflicts.remove(id);
            for(String prefix:new String[]{"seen:","dirty:","remote:","resume:","online:","sent-v2:"}) edit.remove(prefix+id);
            edit.putLong(APPLIED+id,rev);
            if(!account.isEmpty()) edit.putLong("edit:"+id,rev).putBoolean("hidden:"+id,true);
        }
        save(edit.putString("shelf",next.toString()).putString("conflicts",conflicts.toString()));
    }

    private Map<String,Long> exchange(Dav dav,Map<String,Long> outgoing) throws Exception {
        for(int attempt=0;attempt<4;attempt++) {
            Dav.Snapshot saved=dav.get(PATH,true,true);
            JSONObject rows=saved==null?new JSONObject():DavLayout.rows((JSONObject)Dav.parse(saved.text));
            Map<String,Long> all=new HashMap<>();
            for(Iterator<String> keys=rows.keys();keys.hasNext();) {
                String id=keys.next();
                if(!GroupData.id(id)) throw new JSONException("invalid deletion id");
                all.put(id,revision(rows.get(id)));
            }
            boolean changed=false;
            for(var row:outgoing.entrySet()) {
                if(all.getOrDefault(row.getKey(),0L)>=row.getValue()) continue;
                all.put(row.getKey(),row.getValue());
                rows.put(row.getKey(),row.getValue());
                changed=true;
            }
            if(!changed) return all;
            byte[] data=DavLayout.document(rows).toString().getBytes(UTF_8);
            if(data.length>Dav.LIMIT) throw new Dav.Problem("书籍删除记录过大");
            current();
            if(dav.put(PATH,saved==null?null:saved.tag,new Dav.Body(data),null)) return all;
        }
        throw new Dav.Problem("其他设备正在删除书籍，请重新同步");
    }

    private static boolean drop(JSONObject rows,Set<String> keys) {
        boolean changed=false;
        for(String key:keys) if(rows.remove(key)!=null) changed=true;
        return changed;
    }

    void sync(Dav dav) throws Exception {
        current();
        Map<String,Long> pending=queued();
        Map<String,Long> all=exchange(dav,pending);
        if(all.isEmpty()) return;
        apply(all,Collections.emptySet());
        if(pending.isEmpty()) return;
        // A newer explicit restore on either device wins over an old retry.
        JSONObject edits=dav.sync("shelf_edits_v1","{}",doc->{
            boolean changed=false;
            for(var row:pending.entrySet()) {
                String id=row.getKey();
                long rev=row.getValue();
                JSONObject old=doc.has(id)?doc.getJSONObject(id):null;
                if(old!=null && (old.getLong("revision")>rev ||
                        (old.getLong("revision")==rev && old.getBoolean("value")))) continue;
                doc.put(id,new JSONObject().put("revision",rev).put("value",true));
                changed=true;
            }
            return changed;
        });
        Set<String> ids=new HashSet<>();
        for(var row:pending.entrySet()) {
            String id=row.getKey();
            // If this phone reimported offline, retire the old cloud data
            // before publishing that new copy. A newer cloud revision wins.
            if(edits.getJSONObject(id).getLong("revision")==row.getValue()) ids.add(id);
        }
        if(!ids.isEmpty()) eraseRemote(dav,ids);
        SharedPreferences.Editor done=journal.edit();
        pending.forEach((id,rev)->{ if(journal.getLong(QUEUE+id,0)==rev) done.remove(QUEUE+id); });
        save(done);
    }

    private void forgetGroups(Dav dav,Set<String> ids) throws Exception {
        for(int attempt=0;attempt<4;attempt++) {
            Dav.Snapshot groups=dav.get(DavLayout.GROUPS,true,true);
            GroupData data;
            if(groups==null) {
                Dav.Snapshot old=dav.get(Dav.ROOT+ShelfDocument.DOMAIN+".json",true,true);
                if(old==null) return;
                data=old.shelf.data;
            } else data=ShelfDocument.group(groups.text);
            if(!data.forget(ids)) return;
            byte[] bytes=ShelfDocument.encode(data).getBytes(UTF_8);
            if(bytes.length>Dav.LIMIT) throw new Dav.Problem("云端分组超过大小限制");
            if(dav.put(DavLayout.GROUPS,groups==null?null:groups.tag,new Dav.Body(bytes),null)) return;
        }
        throw new Dav.Problem("其他设备正在同步分组，请稍后再试");
    }

    private void eraseRemote(Dav dav,Set<String> ids) throws Exception {
        current();
        // Migrate before pruning so an absent V2 document cannot re-import V1.
        JSONObject records=CloudShelf.records(dav.sync("library_v1",CloudShelf.EMPTY,doc->false));
        Set<String> coverKeys=new HashSet<>();
        for(String id:ids) {
            JSONObject row=records.optJSONObject(id);
            String url=row==null?"":row.getJSONObject("binding").getString("bookUrl");
            coverKeys.add(url.startsWith("local://")?url.substring(8):Wire.digest("online-cover-v1:"+id));
        }
        dav.sync("annotations_v1",CloudShelf.EMPTY,doc->drop(doc.getJSONObject("books"),ids));
        dav.sync(EditionSync.DOMAIN,"{}",doc->{
            boolean changed=false;
            for(Iterator<String> it=doc.keys();it.hasNext();) {
                String key=it.next();
                JSONArray members=doc.getJSONObject(key).getJSONArray("members");
                boolean affected=ids.contains(key);
                for(int j=0;j<members.length() && !affected;j++) affected=ids.contains(members.getString(j));
                if(affected) { it.remove(); changed=true; }
            }
            return changed;
        });
        dav.sync("shelf_order_v1","{\"books\":[]}",doc->{
            JSONArray books=doc.getJSONArray("books");
            int count=books.length();
            for(int i=count-1;i>=0;i--) if(ids.contains(books.getJSONObject(i).getString("book"))) books.remove(i);
            return count!=books.length();
        });
        dav.sync(CoverSync.EDITS,"{}",doc->drop(doc,ids));
        dav.sync(CoverSync.ORIGINALS,"{}",doc->drop(doc,coverKeys));
        current();
        forgetGroups(dav,ids);
        dav.books.delete(ids);
        dav.sync("library_v1",CloudShelf.EMPTY,doc->drop(CloudShelf.records(doc),ids));
    }
}
