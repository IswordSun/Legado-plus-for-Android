// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import java.io.IOException;
import java.util.*;
import org.legado.plus.Books.Book;

/** Sequential, user-initiated changes. The confirm screen owns the original
 * selection. A retry uses the same account, rules and target, never a new search
 * for a book that has already moved. */
final class BatchSwitch {
    record Row(Book book,String status,String message) {
        boolean done() { return status.equals("switched") || status.equals("unread"); }
        boolean retryable() { return status.equals("failed") || status.equals("stopped"); }
    }

    final String account;
    final List<Book> books;
    private final Context app;
    private final List<Row> entries=new ArrayList<>();
    private Online session;
    private String site;
    private boolean running;
    private volatile boolean stopping;

    BatchSwitch(Context context,List<Book> selection) {
        app=context.getApplicationContext();
        account=DavAccount.get(app).id;
        books=Collections.unmodifiableList(new ArrayList<>(selection));
        for(Book book:books) entries.add(new Row(book,"pending",""));
    }

    private boolean current() { return account.equals(DavAccount.get(app).id); }

    List<Sources.Item> sources() throws IOException {
        if(session==null) session=new Online(app);
        if(!current()) throw new Online.Problem("账号已更改，请重新选择");
        return session.enabled();
    }

    synchronized List<Row> rows() { return new ArrayList<>(entries); }
    private synchronized void set(int i,Row row) { entries.set(i,row); }
    void stop() { stopping=true; }

    private Row change(Book book) {
        try {
            boolean unread=new SourceSwitch(app,book,session).applyBatch(site);
            return unread?new Row(book,"unread","保留未读状态"):new Row(book,"switched","已保留阅读位置");
        } catch(SourceSwitch.Review review) {
            return new Row(book,"skipped",review.getMessage());
        } catch(Online.Problem problem) {
            return new Row(book,"failed",problem.getMessage());
        } catch(IOException | RuntimeException invalid) {
            return new Row(book,"failed","换源失败，请检查网络与书源后重试");
        }
    }

    void run(Sources.Item target,boolean retry,Runnable onChange) {
        synchronized(this) {
            if(running || session==null || (retry?!target.url.equals(site):site!=null)) return;
            running=true;
            site=target.url;
            if(retry) for(int i=0;i<entries.size();i++) {
                Row row=entries.get(i);
                if(row.retryable()) entries.set(i,new Row(row.book(),"pending",""));
            }
        }
        boolean changed=false;
        try {
            for(int i=0;i<books.size();i++) {
                if(!entries.get(i).status().equals("pending")) continue;
                Book book=books.get(i);
                if(stopping || Thread.currentThread().isInterrupted() || !current()) {
                    set(i,new Row(book,"stopped","尚未换源，保留原版"));
                    continue;
                }
                set(i,new Row(book,"running",""));
                onChange.run();
                Row row=change(book);
                set(i,row);
                changed|=row.done();
                onChange.run();
            }
        } finally {
            synchronized(this) { stopping=false; running=false; }
            onChange.run();
            if(changed && current()) Sync.request(app);
        }
    }
}
