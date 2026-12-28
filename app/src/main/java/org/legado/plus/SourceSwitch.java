// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.io.IOException;
import java.util.*;
import org.json.*;
import org.legado.plus.Books.Book;
import org.legado.plus.Online.Problem;

/** One explicit, account-scoped choice of edition. Bindings, cached text and
 * annotations keep their original identities, including on round trips. */
final class SourceSwitch {
    private final Context app;
    private final Books books;
    private final Book from;
    private final Online online;
    private final SharedPreferences shelf,home,journal;
    private final String account,root,selection;
    private final Snapshot original;
    private final boolean batch;
    private final String fromSource;

    // A deliberate skip must not be retried as if it were a network failure.
    static final class Review extends Problem {
        Review(String message) { super(message); }
    }

    // Resolve only explicit account associations, never a shared title.
    // A hidden selection stays on record. Restoration can make it visible
    // again without publishing a synthetic choice from another device.
    static final class Selection {
        private final SharedPreferences journal;
        private final Map<String,String> choices=new HashMap<>();
        private final String reading=Sync.readingId();

        Selection(SharedPreferences journal) { this.journal=journal; }

        String include(String id) {
            if(!id.startsWith("cloud://")) return null;
            String root=journal.getString("edition:"+id,null);
            if(root==null) return null;
            String previous=choices.get(root), wanted=journal.getString("chosen:"+root,null);
            if(previous==null || reading.equals(id) || !reading.equals(previous) &&
                    (id.equals(wanted) || !previous.equals(wanted) && id.compareTo(previous)<0))
                choices.put(root,id);
            return root;
        }

        String visible(String id) {
            if(!id.startsWith("cloud://")) return id;
            String root=journal.getString("edition:"+id,null);
            return root==null?id:choices.getOrDefault(root,id);
        }
    }

    static void project(SharedPreferences journal,List<Book> items,Map<String,Integer> rank) {
        Selection selection=new Selection(journal);
        Map<String,Long> latest=new HashMap<>();
        for(Book b:items) {
            b.groupIdentity=selection.include(b.id);
            if(b.groupIdentity!=null) latest.merge(b.groupIdentity,b.displayOpened,Math::max);
            if(b.groupIdentity!=null && rank!=null && rank.containsKey(b.id))
                rank.merge(b.groupIdentity,rank.get(b.id),Math::min);
        }
        items.removeIf(b->b.groupIdentity!=null && !b.id.equals(selection.visible(b.id)));
        for(Book b:items) if(b.groupIdentity!=null) b.displayOpened=latest.get(b.groupIdentity);
    }

    static void selectAdded(Context c,Book added) throws Problem {
        SharedPreferences p=CloudShelf.journal(c,DavAccount.get(c).id);
        synchronized(p) {
            String root=p.getString("edition:"+added.id,null);
            if(root!=null && !added.id.equals(p.getString("chosen:"+root,null)))
                EditionSync.choose(p,root,added.id).apply();
        }
    }

    SourceSwitch(Context context,Book originalBook) throws IOException {
        this(context,originalBook,null);
    }

    SourceSwitch(Context context,Book originalBook,Online batchSession) throws IOException {
        app=context.getApplicationContext();
        account=DavAccount.get(app).id;
        journal=CloudShelf.journal(app,account);
        shelf=app.getSharedPreferences("books-v1",0);
        home=app.getSharedPreferences("home",0);
        books=new Books(app);
        batch=batchSession!=null;
        online=batch?batchSession:new Online(app);
        from=originalBook;
        if(from==null || from.online==null && !(batch && from.cloud && from.id.startsWith("cloud://")))
            throw new Review("本地书无需换源");
        root=journal.getString("edition:"+from.id,from.id);
        selection=journal.getString("chosen:"+root,from.id);
        original=new Snapshot(from.id);
        if(original.pending!=null) throw new Review("请先打开当前版本确认云端进度，再更换书源");
        if(from.online!=null) fromSource=from.online.source;
        else {
            // A cloud-only, unread binding has no local catalogue to migrate.
            // Never load its old site or invent a position on the user's behalf.
            if(original.remote==null || original.row!=null) throw changed();
            try {
                JSONObject remote=new JSONObject(original.remote);
                JSONObject binding=remote.getJSONObject("binding");
                if(!Online.id(binding).equals(from.id) || !same(remote.getString("name"),remote.getString("author")))
                    throw changed();
                if(remote.getJSONObject("positions").length()!=0 || from.lastOpened!=0 || original.offset!=0 || original.dirty!=null)
                    throw new Review("请先打开云端书籍确认阅读位置");
                fromSource=binding.getString("source");
            } catch(JSONException invalid) { throw changed(); }
        }
        check();
    }

    private static Review changed() { return new Review("书架或阅读进度已变化，请重新选择书源"); }

    private final class Snapshot {
        final String id,row,remote,dirty,seen,family;
        final int offset;
        JSONObject pending;
        String revisionId;
        final long revision;
        Snapshot(String id) throws IOException {
            this.id=id;
            String key=CloudShelf.id(id);
            family=journal.getString("edition:"+id,null);
            row=shelf.getString(id,null);
            offset=home.getInt("offset:"+id,0);
            dirty=journal.getString("dirty:"+key,null);
            remote=journal.getString("online:"+key,null);
            seen=journal.getString("seen:"+key,null);
            revision=journal.getLong("edit:"+key,0);
            if(journal.getBoolean("hidden:"+key,false)) throw new Review("该版本已移出书架");
            if(remote!=null) try {
                JSONObject positions=new JSONObject(remote).getJSONObject("positions");
                if(positions.length()>1) throw new Review("该版本有进度冲突，请先在 WebDAV 中选择保留的位置");
                if(positions.length()==1 && !positions.has(seen==null?"":seen)) {
                    if(dirty!=null) throw new Review("本机和云端都有新进度，请先同步并确认阅读位置");
                    revisionId=positions.keys().next();
                    pending=positions.getJSONObject(revisionId);
                }
            } catch(JSONException invalid) { throw changed(); }
        }
        void verify() throws IOException {
            Snapshot now=new Snapshot(id);
            if(Sync.active(id) || !Objects.equals(family,now.family) || offset!=now.offset || revision!=now.revision || !Objects.equals(row,now.row)
                    || !Objects.equals(dirty,now.dirty) || !Objects.equals(remote,now.remote)
                    || !Objects.equals(seen,now.seen)) throw changed();
        }
    }

    private void check() throws IOException {
        OnlineRequest.check();
        if(!account.equals(DavAccount.get(app).id) || !selection.equals(journal.getString("chosen:"+root,from.id))
                || !root.equals(journal.getString("edition:"+from.id,from.id))) throw changed();
        if(!selection.equals(from.id) && !journal.getBoolean("hidden:"+CloudShelf.id(selection),false)
                && (shelf.contains(selection) || journal.contains("online:"+CloudShelf.id(selection)))) throw changed();
        original.verify();
        if(from.cloud) return;
        Book live=books.local(from.id);
        if(live==null || live.online==null || !live.online.catalog.equals(from.online.catalog) ||
                live.chapter!=from.chapter || live.lastOpened!=from.lastOpened || live.percent!=from.percent)
            throw changed();
    }

    List<Sources.Item> enabled() throws IOException {
        check();
        List<Sources.Item> result=online.enabled();
        result.removeIf(item->item.url.equals(from.online.sourceUrl));
        return result;
    }
    private boolean same(String title,String author) {
        return ChapterMatch.key(from.title).equals(ChapterMatch.key(title))
            && ChapterMatch.key(from.author).equals(ChapterMatch.key(author));
    }
    private boolean eligible(JSONObject hit) {
        return !fromSource.equals(hit.optString("source")) &&
            same(hit.optString("name"),hit.optString("author"));
    }
    List<JSONObject> search(String sourceUrl) throws IOException {
        check();
        List<JSONObject> result=new ArrayList<>();
        Set<String> seen=new HashSet<>();
        for(int page=1;;page++) {
            JSONObject response=online.search(sourceUrl,from.title,page);
            JSONArray items=response.optJSONArray("items");
            int before=seen.size();
            for(int i=0;i<items.length();i++) {
                JSONObject hit=items.optJSONObject(i);
                if(hit!=null && seen.add(hit.optString("bookUrl")) && eligible(hit)) result.add(hit);
            }
            if(!batch || !response.optBoolean("hasMore") || result.size()>1) break;
            if(page>=5 || seen.size()==before) throw new Review("搜索分页未能核对完，请单本选择");
            check();
        }
        return result;
    }
    List<JSONObject> cached() throws IOException {
        check();
        List<JSONObject> choices=new ArrayList<>();
        for(Book b:books.list()) {
            if(b.online==null || b.id.equals(from.id) || !root.equals(journal.getString("edition:"+b.id,null))
                    || journal.getBoolean("hidden:"+CloudShelf.id(b.id),false)) continue;
            try {
                choices.add(b.online.binding().put("localEdition",b.id).put("name",b.title).put("author",b.author)
                    .put("sourceName",b.online.sourceName).put("sourceUrl",b.online.sourceUrl)
                    .put("lastChapter",b.online.titles().get(b.count-1)));
            } catch(Problem damaged) { /* A lost catalogue must not block the remaining editions. */ }
            catch(JSONException impossible) { throw changed(); }
        }
        return choices;
    }

    // A second phone may have received the family before opening any of
    // its earlier editions. Resolve the saved binding, not a name search.
    List<JSONObject> linked() throws IOException {
        List<JSONObject> choices=cached();
        if(!journal.contains("chosen:"+root)) return choices;
        for(Book b:CloudShelf.available(app,books.list(),false)) {
            if(!b.cloud || b.id.equals(from.id) || !root.equals(journal.getString("edition:"+b.id,null))) continue;
            String raw=journal.getString("online:"+CloudShelf.id(b.id),null);
            if(raw==null) continue;
            try {
                JSONObject binding=new JSONObject(raw).getJSONObject("binding");
                JSONObject hit=online.describe(b,binding);
                if(eligible(hit)) choices.add(hit.put("cloudEdition",b.id));
            } catch(Problem | JSONException missing) { /* Missing or disabled source, keep other options. */ }
        }
        return choices;
    }

    final class Plan {
        final List<String> titles;
        final String current;
        final int suggested;
        final boolean cloud;
        private final Snapshot prior;
        private final Book book;
        private final JSONObject row,detail;
        private final String catalogText;
        private final boolean complete;
        private final SourceSwitch owner=SourceSwitch.this;

        private Plan(JSONObject hit) throws IOException,JSONException {
            boolean local=hit.has("localEdition");
            detail=local?null:hit.has("cloudEdition")?hit:online.info(hit);
            if(!local && !eligible(detail)) throw new Review("详情中的书名或作者不一致，请选择其他版本");
            String id=local?hit.getString("localEdition"):Online.id(detail);
            if(from.id.equals(id)) throw changed();
            prior=new Snapshot(id);
            String family=journal.getString("edition:"+id,null);
            if(hit.has("cloudEdition") && (!root.equals(family) || !id.equals(hit.getString("cloudEdition"))
                    || prior.remote==null || prior.row!=null)) throw changed();
            if((prior.row!=null || prior.remote!=null || family!=null) && !root.equals(family))
                throw new Review("目标版本已单独加入书架，请直接打开该版本");
            if(batch && prior.pending!=null) throw new Review("目标版本有云端新进度，请单本确认");
            if(local) {
                if(prior.row==null || !root.equals(family)) throw changed();
                row=new JSONObject(prior.row);
                book=books.edition(id,row);
                if(batch && book.online!=null) try {
                    book.online.titles();
                } catch(Problem damaged) {
                    throw new Review("已关联版本的目录损坏，请单本检查");
                }
                catalogText=null;
            } else {
                JSONArray chapters=online.toc(detail);
                catalogText=chapters.toString();
                row=new JSONObject(prior.row==null?"{}":prior.row);
                Books.describeOnline(row,detail);
                row.put("catalog",Wire.digest(catalogText)).put("count",chapters.length());
                book=books.edition(id,row);
                book.online.prepare(chapters);
                if(prior.row!=null) {
                    Book previous=books.edition(id,new JSONObject(prior.row));
                    if(!previous.online.catalog.equals(book.online.catalog)) {
                        previous.online.titles();
                        book.online.migrateUpdates(previous.online,row);
                    }
                }
            }
            if(book.online==null || fromSource.equals(book.online.source) || !same(book.title,book.author))
                throw new Review("请选择同一本书的其他书源");
            titles=book.online.titles();
            boolean unread=from.lastOpened==0 && from.percent==0 && original.offset==0;
            List<String> old=from.cloud?Collections.emptyList():from.online.titles();
            current=from.cloud?"尚未阅读":old.get(from.chapter);
            cloud=prior.pending!=null;
            if(cloud) {
                // This version was inactive when a peer sent a new position.
                // Offer that precise location, without creating a competing edit.
                suggested=book.online.index(prior.pending.getString("chapter"));
                if(suggested<0) throw new Problem("本机目录没有云端进度对应的章节，请联网搜索更新");
                complete=book.address(book.count-1).equals(prior.pending.optString("finishedChapter"));
            } else if(unread) {
                if(batch && (book.lastOpened!=0 || book.percent!=0 || prior.dirty!=null || prior.seen!=null))
                    throw new Review("目标版本已有进度，请单本确认");
                suggested=0;
                complete=false;
            } else {
                ChapterMatch matches=new ChapterMatch(old,titles);
                suggested=matches.map(from.chapter);
                complete=from.percent==100 && matches.map(from.count-1)==titles.size()-1;
            }
            check();
            prior.verify();
        }
    }

    Plan prepare(JSONObject hit) throws IOException {
        check();
        if(!eligible(hit)) throw new Problem("书名或作者不一致");
        try { return new Plan(hit); }
        catch(JSONException invalid) { throw new Problem("无法核对目标版本的目录"); }
    }

    // Count explicit bindings before reading a catalogue. A corrupt or missing
    // edition must not silently turn into a new search for a different URL.
    private JSONObject linkedTarget(String binding) throws IOException {
        if(!journal.contains("chosen:"+root)) return null;
        JSONObject found=null;
        try {
            for(Map.Entry<String,?> entry:journal.getAll().entrySet()) {
                if(!entry.getKey().startsWith("edition:cloud://") || !root.equals(entry.getValue())) continue;
                String id=entry.getKey().substring("edition:".length());
                if(id.equals(from.id)) continue;
                String key=CloudShelf.id(id);
                String local=shelf.getString(id,null), remote=journal.getString("online:"+key,null);
                if(local==null && remote==null) throw changed();
                JSONObject row=new JSONObject(local==null?remote:local);
                JSONObject info=local==null?row.getJSONObject("binding"):row;
                if(!binding.equals(info.getString("source"))) continue;
                if(found!=null || journal.getBoolean("hidden:"+key,false))
                    throw new Review("目标书源有多个版本或已移出的版本，请单本确认");
                if(local!=null) {
                    Book b=books.edition(id,row);
                    if(b.online==null) throw changed();
                    found=b.online.binding().put("localEdition",id).put("name",b.title)
                            .put("author",b.author).put("sourceUrl",b.online.sourceUrl);
                } else {
                    Book b=Books.cloud(id,row.getString("name"),row.getString("author"),0);
                    found=online.describe(b,info).put("cloudEdition",id);
                }
                if(!eligible(found)) throw changed();
            }
            return found;
        } catch(JSONException invalid) { throw changed(); }
    }

    boolean applyBatch(String site) throws IOException {
        if(!batch) throw changed();
        String binding=online.binding(site);
        if(fromSource.equals(binding) || from.online!=null && site.equals(from.online.sourceUrl))
            throw new Review("已在目标书源");
        JSONObject hit=linkedTarget(binding);
        if(hit==null) {
            if(ChapterMatch.key(from.author).isEmpty()) throw new Review("缺少作者，请单本核对");
            List<JSONObject> choices=search(site);
            if(choices.isEmpty()) throw new Review("未找到同名同作者的书");
            if(choices.size()!=1) throw new Review("有多个匹配版本，请单本选择");
            hit=choices.get(0);
        }
        Plan plan=prepare(hit);
        if(plan.suggested<0) throw new Review("无法确定对应章节，请单本选择");
        if(!plan.book.online.source.equals(binding) || !site.equals(plan.book.online.sourceUrl)) throw changed();
        apply(plan,plan.suggested,false);
        return from.lastOpened==0 && from.percent==0 && original.offset==0;
    }

    Book apply(Plan plan,int index,boolean manual) throws IOException {
        if(plan.owner!=this || manual && plan.cloud || index<0 || index>=plan.titles.size() || !manual && index!=plan.suggested)
            throw new Problem("无法确认对应章节，请手选章节");
        check();
        plan.prior.verify();
        File cache=plan.book.online.chapterFile(plan.book.address(index));
        OnlineBook.acquire(cache);
        try { return install(plan,index,manual); }
        finally { OnlineBook.release(cache); }
    }

    private Book install(Plan plan,int index,boolean manual) throws IOException {
        Book target=plan.book;
        String url=target.address(index);
        String text=target.online.read(app,index,false);
        JSONObject fresh=null;
        if(text==null) {
            if(plan.detail==null && !plan.cloud && !batch) throw new Problem("该章未缓存，请联网后通过书源搜索更换");
            fresh=online.chapter(target.online,url);
            text=fresh.optString("text");
        }
        TxtPosition next=new TxtPosition(target.id,url,plan.titles.get(index),text,false,false);
        int offset=0;
        if(plan.cloud) {
            int[] at=Books.locateLoaded(target,index,plan.prior.pending,next);
            if(at==null) throw new Problem("正文已变化，无法定位目标版本的云端进度");
            offset=at[1];
        } else if(!manual && original.offset!=0) {
            TxtPosition old=books.position(from,from.chapter,false);
            offset=old==null?-1:ChapterMatch.passage(old,original.offset,next);
            if(offset<0) throw new Review("没有找到唯一对应的段落，请手选章节从章首阅读");
        }
        boolean finished=!manual && plan.complete;
        boolean keepUnread=batch && from.lastOpened==0 && from.percent==0 && original.offset==0;
        int percent=finished ? 100 : Math.max(1,Math.min(99,
            (int)(100*(index+offset/(double)Math.max(1,next.body.length()))/target.count)));
        // The chapter lock also protects the verified text while a queue is running.
        // Do not hold the reader's sync monitor for large file writes.
        check();
        plan.prior.verify();
        if(plan.catalogText!=null) target.online.install(plan.catalogText);
        else target.online.checkCatalog();
        if(fresh!=null) target.online.storeChapter(url,fresh);
        else if(!text.equals(target.online.read(app,index,false))) throw changed();
        // Recheck both snapshots before changing the shelf. Use the same lock
        // order as CloudShelf.project and keep queue work outside the account lock.
        Book ready;
        synchronized(Sync.class) {
            synchronized(shelf) {
                synchronized(journal) {
                    check();
                    plan.prior.verify();
                    Book previous=books.local(target.id);
                    if(previous!=null && !previous.online.catalog.equals(target.online.catalog))
                        OfflineQueue.get(app).beforeCatalogChange(previous);
                    if(plan.detail!=null) online.verify(plan.detail);
                    if(batch) {
                        if(!target.online.source.equals(online.binding(target.online.sourceUrl))) throw changed();
                        JSONObject linked=linkedTarget(target.online.source);
                        if(linked!=null && !Online.id(linked).equals(target.id)) throw changed();
                    }
                    synchronized(DavAccount.class) {
                        if(!account.equals(DavAccount.get(app).id)) throw changed();
                        SharedPreferences.Editor update=EditionSync.choose(journal,root,target.id);
                        ready=books.commitEdition(target,plan.row,index,offset,keepUnread?0:percent,batch?from:null);
                        if(plan.cloud) update.putString("seen:"+CloudShelf.id(target.id),plan.prior.revisionId);
                        else if(!keepUnread) Sync.stage(journal,update,ready,index,offset,finished);
                        update.apply();
                    }
                }
            }
        }
        OnlineCovers.prefetch(app,ready);
        if(!batch) Sync.request(app);
        return ready;
    }
}
