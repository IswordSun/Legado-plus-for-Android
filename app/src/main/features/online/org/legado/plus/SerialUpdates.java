// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import org.legado.plus.Books.Book;

/** User-initiated, serial catalogue requests. Never fetch bodies in a shelf refresh. */
final class SerialUpdates {
    private final AlertDialog progress;
    private final Future<?> task;
    private volatile boolean stopping;

    // A device preference, not a change to the shared source or catalogue.
    // After switching editions use the same family ID as pinning and groups.
    private static SharedPreferences settings(Context c) {
        return c.getSharedPreferences("serial-refresh-"+DavAccount.get(c).id,Context.MODE_PRIVATE);
    }
    private static String key(Book book) {
        return book.groupIdentity==null?book.id:book.groupIdentity;
    }
    static boolean included(Context c,Book book) {
        return settings(c).getBoolean(key(book),true);
    }
    static void include(Context c,Book book,boolean enabled) {
        SharedPreferences.Editor edit=settings(c).edit();
        if(enabled) edit.remove(key(book)); else edit.putBoolean(key(book),false);
        edit.apply();
    }
    static SerialUpdates shelf(Page page,ExecutorService executor,List<Book> items) {
        List<Book> books=new ArrayList<>();
        SharedPreferences prefs=settings(page);
        for(Book book:items) if(book.online!=null && prefs.getBoolean(key(book),true)) books.add(book);
        if(books.isEmpty()) {
            page.message("没有参与整架刷新的书，可在图书详情中开启");
            return null;
        }
        return new SerialUpdates(page,executor,books,null,null,new Report(page,books.size(),true),null);
    }
    SerialUpdates(Page page,ExecutorService executor,List<Book> books,String visible,Consumer<Book> onRead) {
        this(page,executor,books,visible,onRead,new Report(page,books.size(),books.size()>1),null);
    }

    // Only the failed book identities and counters survive a trip to the login page.
    // Never retain the Activity, a reader callback or loaded chapter arrays.
    private record Target(String id,String title,String catalog,String name,SourceSessions.LoginRequired login) {
        boolean matches(Book b) {
            return b!=null && b.online!=null && id.equals(b.id) && catalog.equals(b.online.catalog)
                    && login.url.equals(b.online.sourceUrl);
        }
    }
    private static final class Report {
        final String account;
        final int total;
        final boolean batch;
        final Map<String,Target> pending=new LinkedHashMap<>();
        int checked,changed,failed,skipped;
        String detail="";
        Report(Page page,int total,boolean batch) {
            account=DavAccount.get(page).id;
            this.total=total;
            this.batch=batch;
        }
        void fail(String title,String reason) {
            if(failed++<3) detail+="\n"+title+" · "+reason;
        }
        void show(Page page,String visible) {
            if(page.isDestroyed() || page.isFinishing() || !account.equals(DavAccount.get(page).id)) return;
            Map<String,List<Target>> groups=new LinkedHashMap<>();
            for(Target target:pending.values())
                groups.computeIfAbsent(target.login.url,k->new ArrayList<>()).add(target);
            List<List<Target>> choices=new ArrayList<>(groups.values());
            String[] names=new String[choices.size()];
            StringBuilder message=new StringBuilder(batch?"已检查 "+checked+" / "+total+" 本，"+changed+" 本有变化"+
                    (skipped==0?"":"，"+skipped+" 本已跳过")+
                    (failed==0?"":"，"+failed+" 本失败"+detail):detail.trim());
            if(!choices.isEmpty()) {
                if(batch) message.append("\n\n").append(pending.size()).append(" 本待登录");
                else message.append(choices.get(0).get(0).title).append("\n登录后可继续刷新目录");
                java.util.Set<String> seen=new java.util.HashSet<>(),duplicates=new java.util.HashSet<>();
                for(List<Target> group:choices)
                    if(!seen.add(group.get(0).name)) duplicates.add(group.get(0).name);
                for(int i=0;i<choices.size();i++) {
                    List<Target> group=choices.get(i);
                    Target first=group.get(0);
                    String name=first.name;
                    if(name.isEmpty() || duplicates.contains(name)) {
                        android.net.Uri site=android.net.Uri.parse(first.login.url);
                        String host=site.getHost()+(site.getPort()<0?"":":"+site.getPort());
                        name=name.isEmpty()?host:name+"（"+host+"）";
                    }
                    names[i]=name+" · "+group.size()+" 本";
                    message.append("\n").append(batch?names[i]:name);
                }
            }
            AlertDialog.Builder result=new AlertDialog.Builder(page)
                    .setTitle(batch?"书架目录刷新结果":choices.isEmpty()?"刷新失败":"需要登录书源")
                    .setMessage(message).setNegativeButton("关闭",null);
            if(choices.size()==1) result.setPositiveButton("登录后继续",
                    (d,i)->signIn(page,visible,choices.get(0)));
            if(choices.size()>1) result.setPositiveButton("选择书源登录",(d,i)->
                    new AlertDialog.Builder(page).setTitle("选择书源登录")
                            .setItems(names,(list,n)->signIn(page,visible,choices.get(n)))
                            .setNegativeButton("取消",(list,n)->show(page,visible))
                            .setOnCancelListener(list->show(page,visible)).show());
            result.show();
        }
        private void signIn(Page page,String visible,List<Target> targets) {
            SourceSessions.LoginRequired login=targets.get(0).login;
            Resume action=new Resume(this,visible,targets);
            if(!page.loginThen(login,ok->action.resume(page,login,ok),action)) show(page,visible);
        }
    }
    record Resume(Report report,String visible,List<Target> targets) implements Page.LoginAction {
        public void resume(Page page,SourceSessions.LoginRequired login,boolean ok) {
            if(page instanceof BookActivity reader) {
                reader.resumeRefresh(visible,book->{
                    if(!targets.get(0).matches(book) || !login.current(reader)) {
                        reader.message("目录或书源已变化，请重新刷新");
                    } else if(ok) reader.refreshCatalog(this);
                    else report.show(reader,visible);
                });
            } else if(page instanceof HomeActivity home && ok) home.resumeRefresh(this);
            else report.show(page,visible);
        }
        SerialUpdates start(Page page,ExecutorService executor,Consumer<Book> onRead) {
            return new SerialUpdates(page,executor,java.util.Collections.emptyList(),visible,onRead,report,targets);
        }
    }

    private SerialUpdates(Page page,ExecutorService executor,List<Book> books,String visible,
                          Consumer<Book> onRead,Report report,List<Target> retry) {
        boolean batch=report.batch;
        int size=retry==null?books.size():retry.size();
        AlertDialog.Builder prompt=new AlertDialog.Builder(page).setTitle(batch?"刷新书架目录":"刷新目录")
                .setMessage(retry==null?books.get(0).title:retry.get(0).title).setCancelable(false);
        if(batch) prompt.setNegativeButton("停止",null);
        progress=prompt.show();
        if(batch) progress.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v->{
            stopping=true;
            progress.setMessage("正在完成当前书籍…");
            v.setEnabled(false);
        });
        task=executor.submit(()->{
            Online online=null;
            Books shelf=new Books(page);
            Book result=null;
            for(int i=0;i<size;i++) {
                if(stopping || Thread.currentThread().isInterrupted()) break;
                if(!report.account.equals(DavAccount.get(page).id)) { stopping=true; break; }
                Target target=retry==null?null:retry.get(i);
                Book book=target==null?books.get(i):shelf.local(target.id);
                if(target!=null) {
                    report.pending.remove(target.id);
                    if(!target.matches(book) || !target.login.current(page) ||
                            !report.account.isEmpty() && CloudShelf.journal(page,report.account)
                                    .getBoolean("hidden:"+CloudShelf.id(target.id),false)) {
                        report.fail(target.title,"书籍或书源已变化，请重新刷新");
                        continue;
                    }
                }
                if(batch && !included(page,book)) { report.skipped++; continue; }
                if(target==null) report.checked++;
                String label=(i+1)+" / "+size+"  ·  "+book.title;
                if(batch) page.runOnUiThread(()->{
                    if(!stopping && progress.isShowing()) progress.setMessage(label);
                });
                try {
                    if(online==null) online=new Online(page);
                    Book updated=online.refresh(book,visible);
                    if(!updated.online.catalog.equals(book.online.catalog)) report.changed++;
                    if(!batch) result=updated;
                } catch(SourceSessions.LoginRequired login) {
                    report.pending.put(book.id,new Target(book.id,book.title,book.online.catalog,
                            book.online.sourceName,login));
                } catch(IOException | RuntimeException error) {
                    report.fail(book.title,error instanceof Online.Problem?error.getMessage():"书源暂不可用，请稍后重试");
                }
            }
            Book refreshed=result;
            page.runOnUiThread(()->{
                if(page.isFinishing() || page.isDestroyed() || !progress.isShowing()) return;
                progress.dismiss();
                if(!report.account.equals(DavAccount.get(page).id)) return;
                if(refreshed!=null) {
                    if(onRead!=null) onRead.accept(refreshed);
                    else page.message(refreshed.online.unreadCount()==0?"目录已是最新":refreshed.online.unreadCount()+" 章更新");
                } else report.show(page,visible);
            });
        });
    }

    void close() {
        stopping=true;
        task.cancel(true);
        progress.dismiss();
    }

    static int count(Book book) { return book.online==null?0:book.online.unreadCount(); }
}
