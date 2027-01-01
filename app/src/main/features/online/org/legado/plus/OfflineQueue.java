// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;
import org.legado.plus.Books.Book;
import static java.nio.charset.StandardCharsets.UTF_8;

/** One local, serialized queue. Active jobs are checkpointed as paused: a
 * process restart must never initiate a new metered download by itself. */
final class OfflineQueue {
    private static OfflineQueue instance;
    static synchronized OfflineQueue get(Context c) {
        if(instance==null) instance=new OfflineQueue(c.getApplicationContext());
        return instance;
    }

    // A dynamic unread selection must never replace a paused range or image repair.
    private static String taskId(String bookId,boolean updates) {
        return updates?bookId+"#updates":bookId;
    }

    static final class Task {
        final String id,bookId,title,sourceName,state,error,catalog,key,loginVersion;
        final int first,last,done,total,missing,failed;
        final boolean artwork,updates;
        private Task(Entry e) {
            id=e.id; bookId=e.bookId; updates=e.updates; title=e.title; sourceName=e.sourceName; state=e.state; error=e.error;
            key=e.key; loginVersion=e.loginVersion;
            catalog=e.catalog; first=e.first; last=e.last; total=e.total(); artwork=e.targets!=null;
            done=e.done; missing=e.missing; failed=e.failed;
        }
        JSONObject json() throws JSONException {
            return new JSONObject().put("id",id).put("title",title).put("state",state).put("error",error)
                .put("bookId",bookId).put("updates",updates).put("sourceName",sourceName).put("first",first).put("last",last).put("total",total).put("done",done)
                .put("missing",missing).put("failed",failed).put("artwork",artwork);
        }
    }

    private static final class Entry {
        final String id,bookId,title,key;
        final int first,pivot;
        final BitSet targets;
        final boolean updates;
        String catalog;
        int last,unread;
        int total() { return updates?unread:targets==null?last-first+1:targets.cardinality(); }
        String sourceName,state="paused",error="",loginVersion="";
        int done,missing,failed;
        long checkpoint;
        Run active;

        Entry(Book b,int from,int to,int start,BitSet art,boolean updates) {
            this.updates=updates;
            if(updates) unread=b.online.unreadCount();
            bookId=b.id; id=taskId(bookId,updates); title=b.title; catalog=b.online.catalog; sourceName=b.online.sourceName;
            key=UUID.randomUUID().toString();
            first=from; last=to; pivot=start; targets=art;
        }
        Entry(JSONObject row) throws JSONException {
            id=row.getString("id"); title=row.getString("title"); sourceName=row.optString("sourceName");
            updates=row.optBoolean("updates");
            bookId=row.optString("bookId",id);
            if(updates) unread=row.getInt("total");
            catalog=row.getString("catalog"); key=row.getString("key");
            first=row.getInt("first"); last=row.getInt("last");
            state=row.getString("state"); error=row.optString("error");
            if(state.equals("failed")) loginVersion=row.optString("loginVersion");
            done=row.getInt("done"); missing=row.getInt("missing"); failed=row.getInt("failed");
            pivot=row.optInt("pivot",first);
            if(row.optBoolean("artwork")) {
                try { targets=BitSet.valueOf(Base64.getDecoder().decode(row.getString("targets"))); }
                catch(IllegalArgumentException bad) { throw new JSONException("下载范围损坏"); }
            } else targets=null;
            int n=total();
            if(pivot<first || pivot>last || n<(updates?0:1) || n!=row.getInt("total") ||
                    updates && (targets!=null || first!=0 || pivot!=0 || n>last+1) ||
                    targets!=null && (first!=0 || targets.length()>last+1) ||
                    !id.equals(taskId(bookId,updates)) || !bookId.matches("cloud://[a-f0-9]{32}") || !key.matches("[a-f0-9-]{36}") ||
                    !catalog.matches("[a-f0-9]{64}") || first<0 || last<first || last>=TxtIndex.MAX_PARTS ||
                    done<0 || done>n || missing<0 || failed<0 || failed>n-done ||
                    !state.matches("paused|failed|cancelled|done")) throw new JSONException("下载记录损坏");
        }
    }

    private final Context app;
    private final Books books;
    private final ExecutorService worker=Executors.newSingleThreadExecutor(r->new Thread(r,"offline-books"));
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Set<Runnable> listeners=new LinkedHashSet<>();
    private boolean pending;
    private final Map<String,Entry> entries=new LinkedHashMap<>();
    private String account;
    private SharedPreferences records;
    private final SharedPreferences.OnSharedPreferenceChangeListener accountListener=(p,k)->selectAccount();

    private OfflineQueue(Context c) {
        app=c; books=new Books(c);
        DavAccount.prefs(c).registerOnSharedPreferenceChangeListener(accountListener);
        selectAccount();
    }
    private synchronized void selectAccount() {
        String now=DavAccount.get(app).id;
        if(now.equals(account)) return;
        for(Entry e:entries.values()) if(e.active!=null) stop(e,"paused");
        entries.clear();
        account=now;
        records=app.getSharedPreferences("offline-queue-v1-"+now,0);
        for(Map.Entry<String,?> cell:records.getAll().entrySet()) {
            try {
                Entry e=new Entry(new JSONObject(cell.getValue().toString()));
                if(!e.id.equals(cell.getKey())) throw new JSONException("下载记录不匹配");
                if(books.local(e.bookId)==null || hidden(e.bookId,now)) forget(e);
                else entries.put(e.id,e);
            } catch(JSONException bad) { records.edit().remove(cell.getKey()).apply(); }
        }
        changed();
    }
    private boolean hidden(String id,String owner) {
        return !owner.isEmpty() && CloudShelf.journal(app,owner).getBoolean("hidden:"+CloudShelf.id(id),false);
    }
    synchronized List<Task> list() {
        selectAccount();
        List<Task> snapshot=new ArrayList<>(entries.size());
        for(Entry e:entries.values()) snapshot.add(new Task(e));
        return Collections.unmodifiableList(snapshot);
    }
    synchronized void listen(Runnable refresh) { listeners.add(refresh); }
    synchronized void unlisten(Runnable refresh) { listeners.remove(refresh); }
    private void changed() {
        if(pending || listeners.isEmpty()) return;
        pending=true;
        main.postDelayed(()->{
            List<Runnable> callbacks;
            synchronized(this) {
                pending=false;
                callbacks=new ArrayList<>(listeners);
            }
            for(Runnable callback:callbacks) callback.run();
        },120);
    }
    private void save(Entry e,boolean force) {
        changed();
        long now=SystemClock.elapsedRealtime();
        if(!force && now-e.checkpoint<1000) return;
        e.checkpoint=now;
        try {
            JSONObject row=new Task(e).json().put("catalog",e.catalog).put("key",e.key)
                    .put("loginVersion",e.loginVersion);
            row.put("pivot",e.pivot);
            if(e.targets!=null) row.put("targets",Base64.getEncoder().encodeToString(e.targets.toByteArray()));
            if(e.active!=null) row.put("state","paused");
            SharedPreferences.Editor edit=records.edit().putString(e.id,row.toString());
            if(e.state.equals("done") || e.state.equals("failed")) {
                // Only Run's background worker reaches a terminal state. Make
                // the result durable before list() can report it to the UI.
                // Otherwise a force-stop can resurrect the paused checkpoint.
                if(!edit.commit()) {
                    e.state="failed";
                    e.error="无法保存下载记录，请检查存储后重试";
                }
            } else edit.apply();
        } catch(JSONException invalid) { throw new AssertionError(invalid); }
    }

    boolean enqueue(Book book,int first,int last) {
        return enqueue(book,first,last,first,null,false);
    }

    boolean enqueueUpdates(Book book) {
        return book!=null && enqueue(book,0,book.count-1,0,null,true);
    }

    synchronized boolean repair(Book book,OfflineCheck.Status status,String mode) {
        selectAccount();
        if(status==null || !status.error.isEmpty() || !status.account.equals(account) ||
                !status.id.equals(book.id) || !status.catalog.equals(book.online.catalog)) return false;
        int start=status.current;
        if("ahead".equals(mode)) {
            int end=Math.min(book.count,start+10)-1;
            return status.checked(end) && enqueue(book,start,end);
        }
        if(!status.complete) return false;
        if("art".equals(mode)) {
            if(!status.needsArt()) return false;
            return enqueue(book,0,book.count-1,start,status.artTargets(),false);
        }
        return "all".equals(mode) && enqueue(book,0,book.count-1,start,null,false);
    }

    private synchronized boolean enqueue(Book book,int first,int last,int pivot,BitSet targets,boolean updates) {
        selectAccount();
        if(book==null || book.online==null || first<0 || last<first || last>=book.count ||
                hidden(book.id,account)) return false;
        Book current=books.local(book.id);
        if(current==null || current.online==null) return false;
        if(updates) {
            if(current.online.unreadCount()==0) return false;
            book=current;
            last=current.count-1;
        } else if(!current.online.catalog.equals(book.online.catalog)) return false;
        Entry previous=entries.get(taskId(book.id,updates));
        if(previous!=null && previous.active!=null) return false;
        if(previous!=null) forget(previous);
        Entry e=new Entry(book,first,last,pivot,targets,updates);
        entries.put(e.id,e);
        schedule(e);
        return true;
    }
    private void schedule(Entry e) {
        e.active=new Run(e,account);
        e.state="queued"; e.error=""; e.loginVersion="";
        save(e,true);
        e.active.future=worker.submit(e.active);
    }
    synchronized void resume(String id) {
        selectAccount();
        Entry e=entries.get(id);
        if(e!=null && e.active==null && !e.state.equals("done")) schedule(e);
    }
    record Challenge(SourceSessions.LoginRequired login,String catalog) {}
    synchronized Challenge challenge(Task task) {
        selectAccount();
        Entry e=entries.get(task.id);
        if(e==null || !e.key.equals(task.key) || !e.state.equals("failed") ||
                e.loginVersion.isEmpty() || !task.loginVersion.equals(e.loginVersion) ||
                hidden(e.bookId,account)) return null;
        Book current=books.local(e.bookId);
        if(current==null || current.online==null || !task.catalog.equals(e.catalog)) return null;
        // Older ranges may already have been mapped onto a newer catalogue.
        // Reject changes during login, not a remapping that preceded it.
        return new Challenge(new SourceSessions.LoginRequired(account,current.online.sourceUrl,e.loginVersion),
                current.online.catalog);
    }
    synchronized boolean resumeAfterLogin(Task task,SourceSessions.LoginRequired login,String catalog) {
        Challenge current=challenge(task);
        if(current==null || !current.catalog.equals(catalog) || !current.login.url.equals(login.url) ||
                !current.login.owner.equals(login.owner) || !current.login.version.equals(login.version)) return false;
        schedule(entries.get(task.id));
        return true;
    }
    private void stop(Entry e,String state) {
        Run run=e.active;
        e.active=null;
        if(run!=null) {
            run.transfer.cancel();
            run.future.cancel(true);
        }
        e.state=state;
        e.error=""; e.loginVersion="";
        save(e,true);
    }
    synchronized void pause(String id) {
        selectAccount();
        Entry e=entries.get(id);
        if(e!=null && e.active!=null) stop(e,"paused");
    }
    synchronized void cancel(String id) {
        selectAccount();
        Entry e=entries.get(id);
        if(e!=null && !e.state.equals("done")) stop(e,"cancelled");
    }
    private File window(Entry e) { return new File(app.getFilesDir(),"chapters-"+e.key); }
    private void forget(Entry e) {
        if(e.active!=null) stop(e,"cancelled");
        records.edit().remove(e.id).apply();
        if(!e.updates) worker.execute(()->window(e).delete());
        changed();
    }
    synchronized void remove(String bookId) {
        removeTask(bookId);
        removeTask(taskId(bookId,true));
    }
    synchronized void removeTask(String id) {
        selectAccount();
        Entry e=entries.remove(id);
        if(e!=null) forget(e);
    }
    synchronized void pruneHidden(String owner) {
        selectAccount();
        if(!owner.equals(account)) return;
        for(Entry e:new ArrayList<>(entries.values())) if(hidden(e.bookId,owner)) removeTask(e.id);
    }

    // The catalogue may be replaced while another book holds the worker.
    // Save queued or paused selections before deleting the old TOC.
    void beforeCatalogChange(Book previous) throws IOException {
        Entry e;
        synchronized(this) {
            selectAccount();
            e=entries.get(previous.id);
            if(e==null || e.state.equals("done") || !e.catalog.equals(previous.online.catalog)) return;
        }
        if(!window(e).exists()) positions(e,previous);
    }

    // A window contains hashes only, never a rule, session, or chapter URL.
    // Resolve all original addresses before starting a changed catalogue.
    private int[] positions(Entry e,Book b) throws IOException {
        int n=e.total();
        int[] result=new int[n];
        File path=window(e);
        if(e.catalog.equals(b.online.catalog)) {
            StringBuilder keys=new StringBuilder(n*64);
            int nSlots=e.last-e.first+1, written=0;
            for(int i=0;i<nSlots;i++) {
                int chapter=e.first+(e.pivot-e.first+i)%nSlots;
                if(e.targets!=null && !e.targets.get(chapter)) continue;
                OnlineRequest.check();
                result[written++]=chapter;
                keys.append(Wire.digest(b.online.link(chapter)));
            }
            OnlineBook.publish(path,(Wire.digest(keys.toString())+keys).getBytes(UTF_8));
        } else {
            Online.Problem stale=new Online.Problem("目录已变动，部分章节找不到，请重新选择范围");
            if(!path.isFile()) throw stale;
            String saved=new String(OnlineBook.read(path,(n+1)*64),UTF_8);
            if(saved.length()!=(n+1)*64 || !saved.startsWith(Wire.digest(saved.substring(64)))) throw stale;
            Map<String,Integer> index=new HashMap<>();
            for(int i=0;i<b.count;i++) {
                OnlineRequest.check();
                index.put(Wire.digest(b.online.link(i)),i);
            }
            for(int i=0;i<n;i++) {
                Integer at=index.get(saved.substring(64*(i+1),64*(i+2)));
                if(at==null) throw stale;
                result[i]=at;
            }
        }
        return result;
    }

    private final class Run implements Runnable {
        final Entry e;
        final String owner;
        Future<?> future;
        final OnlineRequest.Transfer transfer=new OnlineRequest.Transfer(this::validate);
        private String catalog,version;
        private int selected=-1,chapter=-1;
        Run(Entry e,String owner) { this.e=e; this.owner=owner; }
        private Book current() throws IOException {
            OnlineRequest.check();
            if(!owner.equals(DavAccount.get(app).id)) throw new Online.Problem("账号已切换");
            Book b=books.local(e.bookId);
            if(b==null || b.online==null || hidden(e.bookId,owner)) throw new Online.Problem("书籍已移出书架");
            return b;
        }
        private boolean changedSelection(Book b) {
            if(!catalog.equals(b.online.catalog)) return true;
            // current() already decoded the latest bitmap. Within one catalogue
            // readers only clear bits. New entries always change its digest.
            return e.updates && selected>=0 && (b.online.unreadCount()!=selected ||
                    chapter>=0 && !b.online.isNew(chapter));
        }
        private void validate() throws IOException {
            Book b=current();
            if(changedSelection(b))
                throw new Online.Problem("目录已更新，请继续下载以重新定位章节");
            SourceRule rule=Sources.load(app).rules.get(b.online.sourceUrl);
            if(rule==null || !rule.item.enabled || !rule.binding().equals(b.online.source) ||
                    version!=null && !version.equals(rule.version))
                throw new Online.Problem("原书源已停用或变更，请检查书源");
            if(version==null) {
                version=rule.version;
                synchronized(OfflineQueue.this) {
                    if(e.active==this) e.sourceName=rule.item.name;
                }
            }
        }
        private void download() throws IOException {
            for(;;) {
                try { downloadSelection(); return; }
                catch(IOException failure) {
                    if(!e.updates || catalog==null) throw failure;
                    OnlineRequest.check();
                    if(transfer.refusal!=null) throw transfer.refusal;
                    // The catalogue can also change during titles() or an in-flight
                    // save. Reselect only if a newer snapshot actually exists.
                    if(!changedSelection(current())) throw failure;
                }
            }
        }
        private void downloadSelection() throws IOException {
            Book b=current();
            catalog=b.online.catalog;
            int[] order;
            if(e.updates) {
                selected=chapter=-1;
                b.online.titles();
                BitSet unread=b.online.currentUnread(app);
                selected=unread.cardinality();
                synchronized(OfflineQueue.this) {
                    if(e.active!=this) return;
                    e.catalog=catalog;
                    e.last=b.count-1;
                    e.unread=selected;
                    e.done=e.failed=e.missing=0;
                    save(e,true);
                }
                if(unread.isEmpty()) return;
                order=unread.stream().toArray();
            } else {
                validate();
                order=positions(e,b);
            }
            int done=0,missing=0,failed=0,consecutive=0;
            String error="";
            boolean incomplete=false;
            for(int at:order) {
                chapter=at;
                validate();
                if(app.getFilesDir().getUsableSpace()<8L*1024*1024)
                    throw new Online.Problem("可用空间不足，请清理存储后重试");
                try {
                    JSONObject doc;
                    if(e.targets!=null) {
                        // Never let a picture repair fetch a chapter that has
                        // been evicted or damaged since the user checked it.
                        String local=b.online.read(app,at,false);
                        if(local==null) throw new Online.Problem("已存正文有变动，请重新检查缓存");
                        doc=b.online.metadata(app,at,local);
                    } else doc=b.online.document(app,at);
                    done++;
                    consecutive=0;
                    try {
                        if(doc.optBoolean("canRefresh")) {
                            if(b.online.refreshVisual(app,at)) doc=b.online.metadata(app,at,doc.optString("text"));
                            else incomplete=true;
                        }
                    } catch(IOException metadata) { incomplete=true; }
                    for(OnlineArt.Image image:OnlineArt.inspect(app,b.online,doc,true))
                        if(!image.ready()) missing++;
                } catch(IOException fault) {
                    failed++;
                    consecutive++;
                    if(Online.PREVIEW.equals(fault.getMessage())) error=Online.PREVIEW;
                    else if(error.isEmpty()) error=fault instanceof Online.Problem ? fault.getMessage() : "章节未能保存，请检查存储";
                }
                OnlineRequest.check();
                synchronized(OfflineQueue.this) {
                    if(e.active!=this) return;
                    e.done=done; e.failed=failed; e.missing=missing;
                    save(e,false);
                }
                if(transfer.refusal!=null) throw transfer.refusal;
                if(consecutive>=3 || Online.PREVIEW.equals(error)) break;
            }
            validate();
            if(failed>0) throw new Online.Problem(error);
            if(missing>0) throw new Online.Problem("正文可离线阅读");
            if(incomplete) throw new Online.Problem("正文已保留，部分图文信息未能更新");
        }
        @Override public void run() {
            synchronized(OfflineQueue.this) {
                if(e.active!=this) return;
                e.state="running";
                changed();
            }
            OnlineRequest.background.set(transfer);
            String error="下载中断，请检查书源和存储后重试";
            String loginVersion="";
            try { download(); error=""; }
            catch(Online.Problem failed) {
                error=failed.getMessage();
                if(failed instanceof SourceSessions.LoginRequired login) loginVersion=login.version;
            }
            catch(IOException | RuntimeException failed) { /* Do not persist network or parser details. */ }
            catch(OutOfMemoryError low) {
                error="可用内存不足，请稍后重试";
            } finally {
                OnlineRequest.background.remove();
                synchronized(OfflineQueue.this) {
                    if(e.active==this) {
                        e.active=null;
                        e.loginVersion=loginVersion;
                        e.error=error;
                        e.state=error.isEmpty()?"done":"failed";
                        save(e,true);
                        if(!e.updates && e.state.equals("done")) window(e).delete();
                    }
                }
            }
        }
    }
}
