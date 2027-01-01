// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import java.io.*;
import java.nio.file.Files;
import static java.nio.charset.StandardCharsets.UTF_8;
import org.json.*;
import org.legado.plus.Books.Book;

/** Only compiled by --plus-lab. Commands are written to app-private files by adb run-as. */
final class DavReplay {
    static void launch(Activity home) {
        File request=new File(home.getFilesDir(),"dav-request");
        if(!request.isFile() || !home.getPackageName().equals("org.legado.plus.lab")) return;
        try {
            JSONObject job=new JSONObject(new String(Files.readAllBytes(request.toPath()),UTF_8));
            Files.delete(request.toPath());
            Context app=home.getApplicationContext();
            if("columns".equals(job.optString("op"))) {
                new Thread(()->{
                    try {
                        job.put("result",columns((Page)home,new Books(app),find(app,job.getString("id")),job));
                        record(app,job,"columns",true);
                    } catch(Exception e) { record(app,job,e.toString(),false); }
                }).start();
            } else new Thread(()->execute(app,job)).start();
        } catch(Exception e) { throw new IllegalStateException(e); }
    }
    private static void execute(Context c,JSONObject job) {
        try {
            int port=job.getInt("port");
            if(port<=1024 || port>=65536) throw new Exception("port");
            String url="http://127.0.0.1:"+port+"/dav/",op=job.getString("op"),id=job.optString("id");
            Books store=new Books(c);
            if(op.equals("app-update")) {
                UpdateChecks.run();
                record(c,job,"app-update",true);
                return;
            }
            if(op.equals("words")) {
                job.put("result",WordChecks.run(c,job));
                record(c,job,"words",true);
                return;
            }
            if(op.equals("themes")) {
                JSONObject result=job.optBoolean("check")?ThemeChecks.check(c):new JSONObject();
                if(job.has("legacy"))
                    c.getSharedPreferences("home",Context.MODE_PRIVATE).edit().putInt("size",job.getInt("legacy")).commit();
                if(job.optBoolean("malformed"))
                    c.getSharedPreferences("reader-typography",Context.MODE_PRIVATE).edit()
                            .putString("slot-1","1,0,43,6,24,36,52,60,60,1,1")
                            .putString("slot-2","1,0,42,6,24,36,52,60,60,1,3").putInt("current",1).commit();
                if(job.has("preset") && !ReadingStyle.preset(job.getInt("preset"),0).save(c))
                    throw new IOException("theme write");
                if(job.optBoolean("limits")) {
                    ReadingStyle upper=new ReadingStyle(3,42,6,24,36,52,60,60,true,true);
                    ReadingStyle lower=new ReadingStyle(0,12,0,0,0,4,0,0,false,false);
                    if(!ReadingStyle.saveSlot(c,0,upper) || !ReadingStyle.saveSlot(c,1,lower) ||
                            !upper.equals(ReadingStyle.slot(c,0)) || !lower.equals(ReadingStyle.slot(c,1)) ||
                            ReadingStyle.saveSlot(c,3,upper) || ReadingStyle.saveSlot(c,-1,null))
                        throw new IOException("theme limits");
                }
                ReadingStyle current=ReadingStyle.load(c);
                JSONArray slots=new JSONArray();
                for(int i=0;i<3;i++) {
                    ReadingStyle slot=ReadingStyle.slot(c,i);
                    slots.put(slot==null?JSONObject.NULL:slot.size());
                }
                job.put("result",result.put("size",current.size()).put("indent",current.indent())
                        .put("skip",current.skipBlank()).put("slots",slots));
                record(c,job,"themes",true);
                return;
            }
            if(op.equals("connect")) {
                Sync.configure(c,url,"reader","example",true,job.optBoolean("auto",true),job.optBoolean("library",true),
                        job.optBoolean("annotations",true),job.optBoolean("stats",true),
                        job.optBoolean("groups",job.optBoolean("library",true)),job.optBoolean("sources",false),
                        job.optBoolean("fonts",false),job.optBoolean("dictionaries",false),(b,s,ok)->record(c,job,s,ok));
                return;
            }
            if(op.equals("resources")) {
                var account=DavAccount.get(c);
                if(!url.equals(account.url)) throw new Exception("wrong lab account");
                var sync=new ResourceSync(c,account);
                for(ResourceSync.Kind k:ResourceSync.Kind.values()) {
                    if(!job.getString("kind").equals(k.key)) continue;
                    if(job.has("hash")) sync.download(k,job.getString("hash"));
                    var items=new org.json.JSONArray();
                    for(ResourceSync.Item item:sync.list(k)) items.put(item.json().put("id",item.id()).put("installed",item.installed()));
                    job.put("result",items);
                }
                record(c,job,"resources",true);
                return;
            }
            if(op.equals("offlineGroup") && DavAccount.get(c).id.isEmpty()) {
                String created=ShelfGroups.load(c).edit(c,"create",null,job.getString("name"),false,null);
                job.put("movedTo",created);
                record(c,job,"offline",true);
                return;
            }
            if(op.equals("sources") || op.equals("source")) {
                if(!DavAccount.get(c).id.isEmpty() && !url.equals(DavAccount.get(c).url)) throw new Exception("wrong lab account");
                if(op.equals("sources")) { record(c,job,"snapshot",true); return; }
                Sources state=Sources.load(c);
                java.util.List<String> urls=new java.util.ArrayList<>();
                JSONArray list=job.optJSONArray("urls");
                if(list!=null) for(int i=0;i<list.length();i++) urls.add(list.getString(i));
                switch(job.getString("action")) {
                    case "import": state.apply(c,state.preview(job.has("raw")?job.getString("raw"):job.getJSONArray("rules").toString())); break;
                    case "edit": state.edit(c,job.getString("url"),job.getString("raw")); break;
                    case "rename": state.rename(c,job.getString("url"),job.getString("name"),job.optString("group")); break;
                    case "assign": state.assign(c,urls,job.getString("group")); break;
                    case "enable": state.setEnabled(c,urls,job.getBoolean("enabled")); break;
                    case "delete": state.delete(c,urls); break;
                    default: throw new Exception("invalid source action");
                }
                if(!job.optBoolean("sync",true) || DavAccount.get(c).id.isEmpty()) record(c,job,"local",true);
                else Sync.now(c,(book,s,ok)->record(c,job,s,ok));
                return;
            }
            if(op.equals("cover") && (url.equals(DavAccount.get(c).url) || DavAccount.get(c).id.isEmpty())) {
                Book book=find(c,id);
                String action=job.getString("action");
                if(book==null) throw new Exception("missing book");
                if(action.equals("choose") || action.equals("reset"))
                    CloudCovers.edit(c,book,DavAccount.get(c).id,action.equals("choose")?
                            CoverImage.prepare(new File(c.getFilesDir(),"sample-cover")):null);
                else if(!action.equals("state")) throw new Exception("action");
                record(c,job,"local",true);
                return;
            }
            boolean offlineImport=op.equals("import") && job.optBoolean("local") && DavAccount.get(c).id.isEmpty();
            if(!offlineImport && !url.equals(DavAccount.get(c).url)) throw new Exception("not a lab account");
            Book b=find(c,id);
            if(op.equals("notes")) {
                if(b==null || b.cloud) throw new IOException("missing book");
                var titles=store.chapters(b);
                String action=job.optString("action","list");
                if(action.equals("seed")) {
                    JSONArray items=job.getJSONArray("items");
                    for(int n=0;n<items.length();n++) {
                        JSONObject seed=items.getJSONObject(n);
                        int i=seed.getInt("index");
                        TxtPosition p=b.fixed(i)?new TxtPosition(b.id,b.address(i),"","",true,true):store.position(b,i,false);
                        String quote=seed.optString("quote","");
                        int at=p.body.indexOf(quote);
                        if(at<0) throw new IOException("anchor");
                        int end=seed.optBoolean("bookmark")?at:at+quote.length();
                        String note=seed.optString("note","");
                        Marks.Entry prior=at==end?null:Marks.selection(Marks.list(c,id),p,at,end);
                        if(prior!=null && !note.isEmpty()) Marks.edit(c,id,prior,note);
                        else Marks.add(c,id,p,at,end,note);
                    }
                } else if(!action.equals("list")) {
                    Marks.Entry target=null;
                    for(var row:Marks.list(c,id)) if(row.revision.equals(job.getString("revision"))) target=row;
                    if(target==null) throw new IOException("unknown revision");
                    if(action.equals("delete")) Marks.remove(c,id,target);
                    else if(action.equals("edit")) {
                        Marks.edit(c,id,target,job.getString("note"));
                        if(job.optBoolean("checkStale")) {
                            try {
                                Marks.edit(c,id,target,"stale");
                                throw new IOException("stale edit accepted");
                            } catch(JSONException expected) {}
                            try {
                                Marks.remove(c,id,target);
                                throw new IOException("stale removal accepted");
                            } catch(JSONException expected) {}
                        }
                    } else throw new IOException("action");
                }
                String kind=job.optString("kind","全部");
                boolean markdown=job.optBoolean("markdown",true);
                var notes=new ReaderNotes();
                var entries=Marks.list(c,id);
                if(b.rich) notes.prepare(store,b,new ChapterStops(b.linearCount,store.navigation(b),b::logical),entries);
                var items=notes.items(b,titles,entries);
                var selected=ReaderNotes.filter(items,kind,job.optString("query"));
                JSONArray rows=new JSONArray();
                for(var item:selected) rows.put(new JSONObject().put("chapter",item.chapter()).put("title",item.title())
                        .put("kind",item.kind()).put("revision",item.entry().revision));
                ByteArrayOutputStream bytes=new ByteArrayOutputStream();
                if(!selected.isEmpty()) {
                    Marks.verifySelection(c,id,selected);
                    ReaderNotes.write(bytes,b,selected,markdown,kind);
                }
                job.put("result",new JSONObject().put("name",ReaderNotes.filename(b,markdown)).put("rows",rows)
                        .put("data",android.util.Base64.encodeToString(bytes.toByteArray(),android.util.Base64.NO_WRAP))
                        .put("count",selected.size()));
                record(c,job,"notes",true);
                return;
            }
            if(op.equals("find")) {
                if(b==null || b.cloud) throw new IOException("missing local text");
                var titles=store.chapters(b);
                var outline=new ChapterStops(b.linearCount,store.navigation(b),b::logical);
                ReaderFind scan=new ReaderFind(c,b,titles,outline);
                int section=job.optInt("section",-1);
                JSONObject part=section<0?null:store.cachedPage(b,section);
                if(section>=0 && part==null) throw new IOException("missing local section");
                TxtPosition current=part==null?null:new TxtPosition(b.id,b.address(section),titles.get(section),
                        part.getString("text"),b.rich,false);
                var scope=current==null?null:ReaderFind.Section.at(section,current,outline,
                        outline.resolve(section,current,part),job.optInt("offset",0));
                String query=job.getString("query");
                boolean pause=job.optBoolean("pause");
                var main=new android.os.Handler(android.os.Looper.getMainLooper());
                var done=new java.util.concurrent.CountDownLatch(1);
                var observer=new Runnable() {
                    int paused;
                    @Override public void run() {
                        if(scan.done || !scan.error.isEmpty()) done.countDown();
                        else if(pause && scan.scanned>0 && paused==0) {
                            scan.stop();
                            paused=scan.scanned;
                            main.post(()->scan.resume(current,part,this));
                        }
                    }
                };
                main.post(()->scan.start(query,scope,current,part,observer));
                if(!done.await(18,java.util.concurrent.TimeUnit.SECONDS)) {
                    main.post(scan::stop);
                    throw new IOException("scan timed out");
                }
                if(!scan.done) throw new IOException(scan.error);
                JSONArray rows=new JSONArray();
                for(ReaderFind.Hit hit:scan.hits) {
                    int index=hit.chapter();
                    JSONObject doc=b.pdf()?store.pdfHit(b,hit):store.cachedPage(b,index);
                    String body=doc==null?store.read(b,index):doc.getString("text");
                    TxtPosition p=new TxtPosition(b.id,b.address(index),titles.get(index),body,b.rich,false);
                    if(!ReaderFind.valid(hit,p,doc)) throw new IOException("stale search projection");
                    rows.put(new JSONObject().put("chapter",index).put("start",hit.start()).put("end",hit.end())
                            .put("excerpt",hit.excerpt()).put("from",hit.from()).put("to",hit.to())
                            .put("heading",hit.title()).put("rects",b.pdf()?doc.getJSONArray("rects"):null)
                            .put("byte",p.bytes(hit.start())));
                    if(rows.length()==8) break;
                }
                job.put("result",new JSONObject().put("total",scan.total).put("kept",scan.hits.size())
                        .put("scanned",scan.scanned).put("missing",scan.missing).put("skipped",scan.skipped)
                        .put("noText",scan.noText).put("paused",observer.paused).put("hits",rows));
                record(c,job,"find",true);
                return;
            }
            if(op.equals("online")) {
                Online online=new Online(c);
                switch(job.getString("action")) {
                    case "participate":
                        if(b==null || b.online==null) throw new Exception("missing serial");
                        SerialUpdates.include(c,b,job.getBoolean("enabled"));
                        job.put("result",new JSONObject().put("included",SerialUpdates.included(c,b)));
                        break;
                    case "introduction":
                        online.loadIntroduction(b);
                        break;
                    case "search": job.put("result",online.search(job.getString("url"),job.getString("keyword"),job.optInt("page",1))); break;
                    case "info": job.put("result",online.info(job.getJSONObject("hit"))); break;
                    case "searchDetail": {
                        Online.Detail d=online.searchDetail(job.getJSONObject("hit"),null,false);
                        job.put("result",new JSONObject().put("info",d.info()).put("chapters",d.chapters())
                                .put("previewCount",d.previews().cardinality()).put("firstPreview",d.previews().nextSetBit(0)));
                        break;
                    }
                    case "toc": job.put("result",online.toc(job.getJSONObject("info"))); break;
                    case "add":
                        Book added=online.add(job.getJSONObject("info"),job.getJSONArray("chapters"));
                        job.put("result",new JSONObject().put("id",added.id));
                        break;
                    case "refresh":
                    case "updates":
                    case "view": {
                        if("refresh".equals(job.getString("action"))) b=online.refresh(b,job.optString("visible",null));
                        if("view".equals(job.getString("action"))) {
                            int pos=job.getInt("chapter");
                            store.read(b,pos);
                            b.online.displayed(c,pos);
                        }
                        JSONArray unread=new JSONArray();
                        for(int k=0;k<b.count;k++) if(b.online.isNew(k)) unread.put(b.address(k));
                        job.put("result",new JSONObject().put("chapter",b.chapter).put("catalog",b.online.catalog)
                            .put("count",b.count).put("unread",unread));
                        break;
                    }
                    case "link": {
                        BookLink link=new BookLink(c);
                        BookLink.Preview preview=link.preview(job.getString("text"));
                        JSONObject result=new JSONObject(preview.info().toString())
                            .put("chapters",preview.chapters()).put("onShelf",preview.onShelf())
                            .put("id",Online.id(preview.info()));
                        if(job.optBoolean("disable")) Sources.load(c).setEnabled(c,
                            java.util.Collections.singletonList(preview.info().getString("sourceUrl")),false);
                        if(job.optBoolean("syncAfterPreview")) {
                            java.util.concurrent.CountDownLatch settled=new java.util.concurrent.CountDownLatch(1);
                            Sync.now(c,(book,s,ok)->{ if(ok) settled.countDown(); });
                            if(!settled.await(12,java.util.concurrent.TimeUnit.SECONDS))
                                throw new IOException("联测同步失败");
                        }
                        if(job.optBoolean("clear")) DavAccount.clear(c);
                        if(job.optBoolean("confirm")) result.put("added",link.add(preview));
                        job.put("result",result);
                        break;
                    }
                    case "batch": {
                        java.util.Map<String,Book> visible=new java.util.HashMap<>();
                        for(Book item:CloudShelf.visible(c,store.list())) visible.put(item.id,item);
                        JSONArray ids=job.getJSONArray("ids");
                        java.util.List<Book> selected=new java.util.ArrayList<>();
                        for(int i=0;i<ids.length();i++) {
                            Book item=visible.get(ids.getString(i));
                            if(item==null) throw new IOException("book missing from shelf");
                            selected.add(item);
                        }
                        BatchSwitch batch=new BatchSwitch(c,selected);
                        String site=job.getString("url");
                        Sources.Item chosen=batch.sources().stream().filter(s->s.url.equals(site)).findFirst().get();
                        int stopAfter=job.optInt("stopAfter",-1);
                        batch.run(chosen,false,()->{
                            if(stopAfter>0 && batch.rows().stream().filter(r->!r.status().equals("running")
                                    && !r.status().equals("pending")).count()>=stopAfter) batch.stop();
                        });
                        if(job.optBoolean("retry")) batch.run(chosen,true,()->{});
                        JSONArray rows=new JSONArray();
                        for(BatchSwitch.Row row:batch.rows())
                            rows.put(new JSONObject().put("id",row.book().id).put("status",row.status())
                                    .put("message",row.message()));
                        job.put("result",rows);
                        break;
                    }
                    case "switch": {
                        SourceSwitch session=new SourceSwitch(c,b);
                        String site=job.getString("url");
                        java.util.List<JSONObject> matches=job.optBoolean("linked")?session.linked():
                                job.optBoolean("cached")?session.cached():session.search(site);
                        matches.removeIf(hit->!site.equals(hit.optString("sourceUrl")));
                        JSONObject result=new JSONObject().put("matches",matches.size());
                        job.put("result",result);
                        if(matches.isEmpty()) break;
                        SourceSwitch.Plan plan=session.prepare(matches.get(0));
                        result.put("current",plan.current).put("cloud",plan.cloud).put("matched",plan.suggested).put("titles",new JSONArray(plan.titles));
                        if(job.optBoolean("preview")) break;
                        if(job.optBoolean("race")) {
                            store.resume(b,2,0,55,System.currentTimeMillis());
                            Sync.saved(c,b,2,0,false);
                        }
                        Book replaced=session.apply(plan,job.optInt("manual",plan.suggested),job.has("manual"));
                        result.put("id",replaced.id);
                        break;
                    }
                    case "export": {
                        boolean epub=job.getString("format").equals("epub");
                        int cancelAt=job.optInt("cancelAfter",-1);
                        OnlineExport.Result result;
                        try {
                            result=OnlineExport.create(c,b,epub,count->{
                                if(cancelAt>0 && count>=cancelAt) Thread.currentThread().interrupt();
                            });
                        } finally { Thread.interrupted(); }
                        try {
                            result.check(c);
                            JSONObject snapshot=new JSONObject().put("name",result.name()).put("exported",result.exported())
                                    .put("total",result.total()).put("images",result.images()).put("missing",result.missing())
                                    .put("unknown",result.unknown()).put("length",result.file().length());
                            if(!job.optBoolean("brief"))
                                snapshot.put("data",java.util.Base64.getEncoder().encodeToString(
                                        OnlineBook.read(result.file(),2*1024*1024)));
                            job.put("result",snapshot);
                        } finally { result.file().delete(); }
                        break;
                    }
                    case "offline": {
                        OfflineCheck.Status s=OfflineCheck.scan(c,b,job.optInt("current",b.chapter),
                            job.optBoolean("images",true),job.optInt("stopAfter",b.count));
                        JSONArray readable=new JSONArray(),damaged=new JSONArray();
                        for(int k=0;k<b.count;k++) {
                            if(s.readable(k)) readable.put(k);
                            if(s.damaged(k)) damaged.put(k);
                        }
                        JSONObject result=new JSONObject().put("checked",s.checked).put("total",s.total)
                            .put("ready",s.ready).put("missing",s.missing).put("broken",s.broken)
                            .put("continuous",s.continuous).put("unknown",s.unknown)
                            .put("missingImages",s.missingImages).put("imageChapters",s.imageChapters)
                            .put("limited",s.limited).put("readable",readable).put("damaged",damaged)
                            .put("complete",s.complete).put("error",s.error);
                        if(job.has("repair")) result.put("enqueued",
                            OfflineQueue.get(c).repair(b,s,job.getString("repair")));
                        job.put("result",result);
                        break;
                    }
                    case "download": {
                        OfflineQueue q=OfflineQueue.get(c);
                        switch(job.getString("command")) {
                            case "enqueue":
                                if(!q.enqueue(b,job.getInt("first"),job.getInt("last"))) throw new Exception("range");
                                break;
                            case "updates":
                                if(!q.enqueueUpdates(b)) throw new Exception("updates");
                                break;
                            case "clear": q.removeTask(id); break;
                            case "pause": q.pause(id); break;
                            case "cancel": q.cancel(id); break;
                            case "resume": q.resume(id); break;
                            case "remove": q.remove(id); break;
                            case "list": break;
                            default: throw new Exception("command");
                        }
                        JSONArray tasks=new JSONArray();
                        for(OfflineQueue.Task t:q.list()) tasks.put(t.json());
                        job.put("result",new JSONObject().put("tasks",tasks));
                        break;
                    }
                    case "illustrations": {
                        int n=job.optInt("index",job.optInt("chapter",0));
                        boolean refreshed=job.optBoolean("refresh") && b.online.refreshVisual(c,n);
                        JSONObject doc=store.page(b,n);
                        OnlineArt.Image[] files=OnlineArt.resolve(c,b.online,doc,job.optBoolean("repair"));
                        String text=doc.getString("text");
                        TxtPosition position=new TxtPosition(id,b.address(n),store.chapters(b).get(n),text,false,false);
                        JSONArray results=new JSONArray();
                        for(int k=0;k<files.length;k++)
                            results.put(new JSONObject().put("offset",doc.getJSONArray("illustrations").getJSONObject(k)
                                    .getInt("offset")).put("ready",files[k].ready()));
                        boolean ok=true;
                        int placements=0;
                        for(int at=0;at>=0;) {
                            ReaderSlice slice=new ReaderSlice(position,doc,at);
                            placements+=slice.illustrations.size();
                            int end=slice.next<0?position.body.length():slice.next;
                            for(int j=at;j<=end;j++) {
                                if(slice.raw(slice.offset(j))!=j || slice.rawEnd(slice.endOffset(j))!=j) ok=false;
                            }
                            for(ReaderSlice.Illustration slot:slice.illustrations) {
                                int source=position.offset(results.getJSONObject(slot.index()).getInt("offset"));
                                if(slice.raw(slot.position())!=source || slice.rawEnd(slot.position()+1)!=source) ok=false;
                            }
                            at=slice.next;
                        }
                        job.put("result",new JSONObject().put("text",text).put("document",position.document)
                                .put("images",results).put("notes",doc.has("notes")?doc.getJSONArray("notes"):new JSONArray())
                                .put("refreshed",refreshed).put("canRefresh",doc.optBoolean("canRefresh"))
                                .put("roundtrip",ok && placements==files.length));
                        break;
                    }
                    case "read":
                        int i=job.getInt("chapter");
                        JSONObject read=new JSONObject().put("text",store.read(b,i))
                                .put("title",store.chapters(b).get(i)).put("url",b.address(i));
                        if(job.optBoolean("verifyWebFont"))
                            read.put("glyphs",WebFontChecks.check(c,store.cachedPage(b,i)));
                        job.put("result",read);
                        break;
                    default: throw new Exception("online action");
                }
                record(c,job,"online",true);
                return;
            }
            if(op.equals("organize")) {
                ShelfGroups groups=ShelfGroups.load(c);
                java.util.List<Book> selected=new java.util.ArrayList<>();
                JSONArray ids=job.optJSONArray("books");
                if(ids!=null) for(int i=0;i<ids.length();i++) selected.add(find(c,ids.getString(i)));
                String group=groups.edit(c,job.getString("action"),job.has("group")?job.getString("group"):null,
                        job.optString("name"),job.optBoolean("enabled"),selected);
                job.put("movedTo",group);
                if(job.optBoolean("local")) { record(c,job,"local",true); return; }
            }
            if(op.equals("stats") && job.has("seconds")) {
                if(b==null || !b.kindle) throw new Exception("expected local test book");
                ReadingStats.record(c,b,job.getInt("day"),job.getLong("seconds"));
            }
            if(op.equals("open")) {
                // A headless snapshot includes the completed annotation merge.
                Sync.open(c,b,(book,s,notes)->notes.whenComplete((ignored,error)->{
                    if(book==null || book.online==null) { record(c,job,s,book!=null); return; }
                    // The headless probe has no Activity to load the target page.
                    new Thread(()->{
                        try {
                            book.online.titles();
                            CloudShelf.OnlinePosition target=CloudShelf.pending(c,book);
                            if(target!=null) {
                                int[] at=store.locate(book,target.anchor,true);
                                String trail=ResumeTrail.capture(c,target.account,store,book,target.anchor,at);
                                if(at==null || !target.display(c,store,book,at,trail)) throw new IOException();
                            }
                            record(c,job,s,true);
                        } catch(IOException failure) { record(c,job,"未能打开目标章节",false); }
                    }).start();
                }));
                return;
            }
            if(op.equals("keep")) store.keep(b);
            if(op.equals("file")) {
                String type=Publication.format(job.getString("format"));
                File sample=new File(c.getFilesDir(), "sample."+type);
                b=store.add(android.net.Uri.fromFile(sample));
                if(!b.id.equals(id)) throw new Exception("unexpected hash");
                CloudShelf.membership(c,b,false);
            }
            if(op.equals("import")) {
                byte[] raw=job.getString("raw").getBytes(UTF_8);
                b=store.addCloud(new ByteArrayInputStream(raw),id,"星港样书","虚构作者");
                CloudShelf.membership(c,b,false);
                if(offlineImport) { record(c,job,"offline",true); return; }
            }
            if(op.equals("remove") || op.equals("restore")) {
                for(Book local:store.list()) if(local.id.equals(id)) b=local;
                CloudShelf.membership(c,b,op.equals("remove"));
            }
            if(op.equals("edit")) {
                int index=job.getInt("index");
                TxtPosition p=new TxtPosition(id,b.address(index),store.chapters(b).get(index),store.read(b,index),b.rich,b.fixed(index));
                String quote=job.getString("quote");
                int start=p.body.indexOf(quote);
                if(start<0) throw new Exception("anchor");
                Sync.reading(c,id,true);
                if(job.optBoolean("bookmarkOnly")) {
                    Marks.add(c,id,p,start,start,"");
                } else if(job.has("note")) {
                    Marks.add(c,id,p,start,start,"");
                    Marks.add(c,id,p,start,start+quote.length(),job.getString("note"));
                }
                store.resume(b,index,start,50,System.currentTimeMillis());
                Sync.saved(c,b,index,start,false);
                Sync.reading(c,id,false);
            }
            if(op.equals("delete")) for(Marks.Entry e:Marks.list(c,id))
                if(e.note.equals(job.getString("note"))) Marks.remove(c,id,e);
            if(op.equals("resolve")) {
                JSONObject pos=conflicts(c).getJSONObject(CloudShelf.id(id)).getJSONObject("positions");
                for(java.util.Iterator<String> it=pos.keys();it.hasNext();) {
                    String key=it.next();
                    int index=job.getInt("index");
                    String address=b.online==null?id+"/"+index:b.address(index);
                    if(pos.getJSONObject(key).getString("chapter").equals(address)) {
                        ProgressChoice draft=new ProgressChoice(c,DavAccount.get(c).id,CloudShelf.id(id));
                        Sync.resolve(c,draft,key,(book,s,ok)->record(c,job,s,ok));
                        return;
                    }
                }
                throw new JSONException("no candidate");
            }
            if(op.equals("folders") || op.equals("state") || op.equals("probe") || op.equals("snapshot")) record(c,job,"snapshot",true);
            else Sync.now(c,(book,s,ok)->record(c,job,s,ok));
        } catch(Exception e) { record(c,job,e.toString(),false); }
    }
    private static byte[] imageDigest(String path) throws Exception {
        var digest=java.security.MessageDigest.getInstance("SHA-256");
        try(var input=new FileInputStream(path)) {
            byte[] buf=new byte[16384];
            for(int size;(size=input.read(buf))!=-1;) digest.update(buf,0,size);
        }
        return digest.digest();
    }

    // Exercise the live window cuts and column layout. Return offsets and
    // fingerprints only, keeping the publication inside the isolated app.
    private static JSONArray columns(Page host,Books store,Book book,JSONObject job) throws Exception {
        if(book==null || !book.rich || book.online!=null) throw new IOException("local book required");
        int first=job.getInt("index"),limit=job.getInt("limit");
        if(first<0 || limit>book.linearCount || limit<=first) throw new IOException("invalid range");
        int width=job.optInt("width",840),height=job.optInt("height",1440);
        var titles=store.chapters(book);
        var outline=new ChapterStops(book.linearCount,store.navigation(book),book::logical);
        var pager=new ReaderPageIndex();
        var style=ReadingStyle.load(host);
        var setup=new java.util.concurrent.FutureTask<>(()->pager.columns(host,book,width,height,style,false));
        var media=new java.util.concurrent.FutureTask<>(()->new ReaderImages(host.label("",style.size(),Page.INK,false)));
        host.runOnUiThread(setup);
        host.runOnUiThread(media);
        ReaderImages images=media.get();
        JSONArray result=new JSONArray();
        try {
            var columns=setup.get();
            var files=new java.util.HashMap<String,byte[]>();
            for(int i=first;i<limit;i++) {
                var doc=store.page(book,i,width,height,false);
                String title=titles.get(i);
                var p=new TxtPosition(book.id,book.address(i),title,doc.getString("text"),true,false);
                var part=outline.resolve(i,p,doc);
                StringBuilder stream=new StringBuilder();
                JSONArray breaks=new JSONArray();
                JSONArray opening=new JSONArray();
                var turns=new java.util.BitSet();
                android.graphics.Paint body=null;
                var artwork=java.security.MessageDigest.getInstance("SHA-256");
                int count=0,pictures=0,windows=0;
                for(int at=0;at>=0;) {
                    RichPage view=columns.page(p,doc,at,title,images,null,part,new OnlineArt.Image[0],true);
                    var layout=columns.layout(view);
                    if(body==null && job.optBoolean("checkGlyphs")) body=layout.getPaint();
                    count+=ReaderViewport.columns(layout,width-2*style.inset(host,width)).pages();
                    windows++;
                    var text=view.content;
                    int[] art=new int[text.length()];
                    var spans=text.getSpans(0,text.length(),ReaderImages.Illustrated.class);
                    java.util.Arrays.sort(spans,java.util.Comparator.comparingInt(text::getSpanStart));
                    for(var image:spans) {
                        String path=image.picture().path;
                        if(!files.containsKey(path)) files.put(path,imageDigest(path));
                        artwork.update(files.get(path));
                        java.util.Arrays.fill(art,text.getSpanStart(image),text.getSpanEnd(image),pictures+1);
                        pictures++;
                    }
                    int last=0;
                    for(int line=0;line<layout.getLineCount();line++) {
                        int start=layout.getLineStart(line),end=layout.getLineEnd(line);
                        if(at==0 && line<4) opening.put(view.slice.raw(start));
                        turns.set(stream.length());
                        if(start!=last || end<start) throw new IOException("column gap");
                        last=end;
                        if(start<end && ("，。！？；：、」』）》〉〕】”’".indexOf(text.charAt(start))>=0 ||
                                "「『（《〈〔【“‘".indexOf(text.charAt(end-1))>=0))
                            breaks.put(view.slice.raw(start));
                        for(int j=start;j<end;j++) {
                            if(art[j]!=0) {
                                if(j==0 || art[j-1]!=art[j]) stream.append('\ufffc');
                            } else if(!Character.isWhitespace(text.charAt(j)) && !Character.isSpaceChar(text.charAt(j)))
                                stream.append(text.charAt(j));
                        }
                    }
                    if(last!=text.length()) throw new IOException("incomplete layout");
                    int next=view.slice.next>=0?view.slice.next:view.sectionEnd;
                    if(next>=0 && next<=at) throw new IOException("stalled window");
                    at=next;
                }
                byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(stream.toString().getBytes(UTF_8));
                int pairs=0,splitPairs=0;
                var corrections=java.util.regex.Pattern.compile(
                        "\\([㐀-鿿\\ufffc]{1,6}\\)\\[[㐀-鿿\\ufffc]{1,6}\\]").matcher(stream);
                while(corrections.find()) {
                    pairs++;
                    int edge=turns.nextSetBit(corrections.start()+1);
                    if(edge>=0 && edge<corrections.end()) splitPairs++;
                }
                int titlesFound=0,splitTitles=0;
                var works=java.util.regex.Pattern.compile("《[㐀-鿿〇○]{1,8}》|〈[㐀-鿿〇○]{1,8}〉").matcher(stream);
                while(works.find()) {
                    titlesFound++;
                    int edge=turns.nextSetBit(works.start()+1);
                    if(edge>=0 && edge<works.end()) splitTitles++;
                }
                JSONObject row=new JSONObject().put("index",i).put("pages",count).put("windows",windows)
                        .put("document",p.document).put("sourceBytes",p.bytes(p.body.length()))
                        .put("opening",opening).put("endnotes",doc.optJSONArray("endnotes"))
                        .put("pairs",pairs).put("splitPairs",splitPairs)
                        .put("workTitles",titlesFound).put("splitTitles",splitTitles)
                        .put("artwork",android.util.Base64.encodeToString(artwork.digest(),android.util.Base64.NO_WRAP))
                        .put("pictures",pictures).put("breaks",breaks).put("length",stream.codePointCount(0,stream.length()))
                        .put("digest",android.util.Base64.encodeToString(digest,android.util.Base64.NO_WRAP));
                if(job.optBoolean("checkGlosses")) {
                    JSONArray edges=new JSONArray();
                    int previous=0,offset=0;
                    for(int bit=turns.nextSetBit(0);bit>=0;bit=turns.nextSetBit(bit+1)) {
                        offset+=stream.codePointCount(previous,bit);
                        edges.put(offset);
                        previous=bit;
                    }
                    row.put("turns",edges);
                }
                if(body!=null) {
                    JSONArray missing=new JSONArray();
                    for(int cp:stream.codePoints().distinct().toArray()) {
                        if(cp!=0xfffc && !LocalFonts.glyphPaint(body,cp).hasGlyph(new String(Character.toChars(cp))))
                            missing.put(cp);
                    }
                    row.put("missing",missing);
                }
                result.put(row);
            }
        } finally { pager.close(); host.runOnUiThread(images::close); }
        return result;
    }

    private static Book find(Context c,String id) {
        for(Book b:CloudShelf.visible(c,new Books(c).list())) if(b.id.equals(id)) return b;
        return null;
    }
    private static JSONObject conflicts(Context c) throws Exception {
        return new JSONObject(CloudShelf.journal(c,DavAccount.get(c).id).getString("conflicts","{}"));
    }
    private static void record(Context c,JSONObject job,String status,boolean ok) {
        try {
            String id=job.optString("id");
            JSONObject reply=new JSONObject().put("ok",ok).put("status",status).put("token",job.getString("token"))
                    .put("conflicts",conflicts(c).length());
            if(job.has("result")) reply.put("result",job.get("result"));
            if(job.has("movedTo")) reply.put("movedTo",job.getString("movedTo"));
            if("sources".equals(job.optString("op")) || "source".equals(job.optString("op"))) {
                JSONArray rows=new JSONArray();
                Sources sources=Sources.load(c);
                if(!job.optBoolean("brief")) for(Sources.Item item:sources.items()) rows.put(new JSONObject(sources.read(item.url)));
                reply.put("sourceCount",sources.items().size());
                reply.put("sources",rows).put("sourceError",ok?"":status);
            }
            if("folders".equals(job.optString("op")) || "organize".equals(job.optString("op"))) {
                ShelfGroups state=ShelfGroups.load(c);
                JSONArray groups=new JSONArray(),pins=new JSONArray();
                java.util.List<Book> shelf=CloudShelf.visible(c,new Books(c).list());
                JSONArray visible=new JSONArray();
                JSONObject opened=new JSONObject(),display=new JSONObject();
                for(Book item:shelf) {
                    visible.put(item.id);
                    opened.put(item.id,item.lastOpened);
                    display.put(item.id,item.displayOpened);
                    if(state.pinned(item)) pins.put(item.id);
                }
                reply.put("visible",visible).put("lastOpened",opened).put("displayOpened",display)
                        .put("last",c.getSharedPreferences("home",0).getString("last",""));
                for(ShelfGroups.Group group:state.groups()) {
                    JSONArray members=new JSONArray();
                    for(Book item:shelf) if(state.contains(group.id,item)) members.put(item.id);
                    groups.put(new JSONObject().put("id",group.id).put("name",group.name)
                            .put("pinned",group.pinned).put("members",members));
                }
                reply.put("groups",groups).put("pinned",pins).put("groupError",state.error);
            }
            if("stats".equals(job.optString("op")) || "snapshot".equals(job.optString("op")))
                reply.put("stats",ReadingStats.combined(c));
            Book b=find(c,id);
            if(b!=null) {
                reply.put("cloud",b.cloud).put("temporary",b.temporary).put("name",b.title);
                reply.put("intro",b.intro).put("readingState",ShelfView.state(b)).put("shelfType",ShelfView.type(b))
                        .put("refreshEnabled",SerialUpdates.included(c,b));
                if("cover".equals(job.optString("op"))) {
                    String key=CloudShelf.id(b.id);
                    SharedPreferences p=CloudCovers.index(c,DavAccount.get(c).id);
                    reply.put("cover",new JSONObject().put("hash",p.getString(b.id,""))
                            .put("revision",p.getLong("revision:"+key,0))
                            .put("custom",CloudCovers.canReset(c,b)).put("pending",p.getBoolean("pending:"+key,false)));
                }
                if(b.kindle) {
                    reply.put("format",b.format).put("count",b.count);
                    if("probe".equals(job.optString("op"))) {
                        Books books=new Books(c);
                        JSONObject page=books.page(b,job.getInt("index"),job.optInt("width",800),
                                job.optInt("height",1200),job.optBoolean("single"));
                        reply.put("page",page).put("navigation",books.navigation(b));
                        if(job.has("openingOffsets")) {
                            JSONArray offsets=job.getJSONArray("openingOffsets"),samples=new JSONArray();
                            ProgressPreview preview=new ProgressPreview(books,b);
                            for(int i=0;i<offsets.length();i++)
                                samples.put(preview.opening(job.getInt("index"),offsets.getInt(i)));
                            reply.put("opening",samples);
                        }
                        if(page.has("fonts")) {
                            ReaderFonts fonts=new ReaderFonts(page);
                            int family=page.getJSONArray("fonts").getJSONObject(0).getInt("family");
                            android.graphics.Paint paint=new android.graphics.Paint();
                            paint.setTextSize(48);
                            reply.put("defaultWidth",paint.measureText("TIDE"));
                            android.graphics.Typeface face=fonts.face(family,android.graphics.Typeface.NORMAL);
                            reply.put("loaded",face!=null);
                            paint.setTypeface(face);
                            reply.put("embeddedWidth",paint.measureText("TIDE"));
                        }
                    }
                    int offset=c.getSharedPreferences("home",0).getInt("offset:"+id,0);
                    try {
                        reply.put("position",new Books(c).anchor(b,b.chapter,offset,b.percent==100));
                        if(b.online!=null) b.online.titles();
                    } catch(Online.Problem corrupt) {
                        // Preserve the original failure if even the diagnostic snapshot
                        // cannot read the same broken catalogue.
                        if(ok || b.online==null) throw corrupt;
                        reply.put("catalogError",corrupt.getMessage());
                    }
                    JSONArray marks=new JSONArray();
                    for(Marks.Entry e:Marks.list(c,id))
                        marks.put(new JSONObject().put("bookmark",e.bookmark()).put("start",e.start)
                            .put("quote",e.quote).put("note",e.note).put("index",b.online==null?e.index:b.markIndex(e)));
                    reply.put("marks",marks);
                }
            }
            // adb may still have the previous result open. Publish the entire
            // JSON atomically so that a poll never reads mixed UTF-8 records.
            File dir=c.getFilesDir(),tmp=File.createTempFile("dav-reply-", ".tmp",dir);
            try {
                Files.write(tmp.toPath(),reply.toString().getBytes(UTF_8));
                Files.move(tmp.toPath(),new File(dir,"dav-result").toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } finally { Files.deleteIfExists(tmp.toPath()); }
        } catch(Exception e) { throw new IllegalStateException(e); }
    }
}
