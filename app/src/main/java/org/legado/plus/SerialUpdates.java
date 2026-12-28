// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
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
        return new SerialUpdates(page,executor,books,null,null,true);
    }
    SerialUpdates(Page page,ExecutorService executor,List<Book> books,String visible,Consumer<Book> onRead) {
        this(page,executor,books,visible,onRead,books.size()>1);
    }
    private SerialUpdates(Page page,ExecutorService executor,List<Book> books,String visible,
                          Consumer<Book> onRead,boolean batch) {
        String account=DavAccount.get(page).id;
        AlertDialog.Builder prompt=new AlertDialog.Builder(page).setTitle(batch?"刷新书架目录":"刷新目录")
                .setMessage(books.get(0).title).setCancelable(false);
        if(batch) prompt.setNegativeButton("停止",null);
        progress=prompt.show();
        if(batch) progress.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v->{
            stopping=true;
            progress.setMessage("正在完成当前书籍…");
            v.setEnabled(false);
        });
        task=executor.submit(()->{
            Online online=null;
            int changed=0,failed=0,checked=0;
            String detail="";
            Book result=null;
            for(Book book:books) {
                if(stopping || Thread.currentThread().isInterrupted()) break;
                if(!account.equals(DavAccount.get(page).id)) { stopping=true; break; }
                if(batch && !included(page,book)) continue;
                String label=(++checked)+" / "+books.size()+"  ·  "+book.title;
                if(batch) page.runOnUiThread(()->{
                    if(!stopping && progress.isShowing()) progress.setMessage(label);
                });
                try {
                    if(online==null) online=new Online(page);
                    Book updated=online.refresh(book,visible);
                    if(!updated.online.catalog.equals(book.online.catalog)) changed++;
                    if(!batch) result=updated;
                } catch(IOException | RuntimeException error) {
                    if(failed++<3) detail+="\n"+book.title+" · "+
                            (error instanceof Online.Problem?error.getMessage():"书源暂不可用，请稍后重试");
                }
            }
            Book refreshed=result;
            String failure=detail.trim();
            String message="已检查 "+checked+" / "+books.size()+" 本，"+changed+" 本有变化"+
                    (failed>0?"，"+failed+" 本失败"+detail:"");
            page.runOnUiThread(()->{
                if(page.isFinishing() || page.isDestroyed() || !progress.isShowing()) return;
                progress.dismiss();
                if(refreshed!=null) {
                    if(onRead!=null) onRead.accept(refreshed);
                    else page.message(refreshed.online.unreadCount()==0?"目录已是最新":refreshed.online.unreadCount()+" 章更新");
                } else new AlertDialog.Builder(page).setTitle(batch?"书架目录刷新结果":"刷新失败")
                        .setMessage(batch?message:failure)
                        .setPositiveButton("关闭",null).show();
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
