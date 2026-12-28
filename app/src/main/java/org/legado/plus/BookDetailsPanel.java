// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Dialog;
import android.app.Fragment;
import android.app.FragmentManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Collections;
import java.util.Locale;
import org.json.JSONException;
import org.json.JSONObject;
import org.legado.plus.Books.Book;
import org.legado.plus.OfflineCheck.Status;
import static org.legado.plus.Page.*;

/** A local snapshot, not a request to open, materialize or update the book. */
@SuppressWarnings("deprecation")
public final class BookDetailsPanel extends Fragment {
    private static final String TAG="book-details";
    private static final int LIMIT=100;
    private enum Action { SHOW, READ, COVER, OFFLINE, REFRESH, INCLUDE, INTRO, RESTORE }
    private final Handler main=new Handler(Looper.getMainLooper());
    private Context app;
    private SharedPreferences journal,shelf;
    private String owner;
    private Book book;
    private boolean closed;
    private int offset;
    private Thread resolving,checking;
    private Dialog dialog;
    private View host;
    private ScrollView scroll;
    private TextView stored,hint,task,fetch;
    private Switch include;
    private OfflineQueue queue;
    private boolean downloading;
    private boolean acting,refreshAfterAction;
    private final Runnable update=this::downloadChanged;
    private final Runnable reload=()->resolve(Action.SHOW);
    private final View.OnLayoutChangeListener resize=(v,l,t,r,b,ol,ot,or,ob)->{
        if(r-l!=or-ol) fit(r-l);
    };
    private final SharedPreferences.OnSharedPreferenceChangeListener watch=(prefs,key)->{
        if(closed || !isResumed()) return;
        if(!current()) { close(); return; }
        if(prefs==journal && key!=null && key.startsWith("hidden:") &&
                (book.kindle || book.cloud) && key.equals("hidden:"+CloudShelf.id(book.id)) &&
                journal.getBoolean(key,false)) {
            close();
            return;
        }
        boolean edition=prefs==journal && key!=null && (key.equals("edition:"+book.id) ||
                book.groupIdentity!=null && key.equals("chosen:"+book.groupIdentity));
        if(key==null || edition || prefs==shelf && key.equals(book.id) || prefs==journal &&
                (key.equals("shelf") || key.equals("resume:"+CloudShelf.id(book.id)) || key.equals("conflicts"))) {
            // A background sync also writes the shared projection when only
            // another book changes. Do not discard an explicit user action.
            if(acting && key!=null && !edition && (prefs!=shelf || prefs.contains(key))) {
                refreshAfterAction=true;
                return;
            }
            main.removeCallbacks(reload);
            main.post(reload);
        }
    };

    static void open(HomeActivity page,Book book) {
        FragmentManager fm=page.getFragmentManager();
        if(book==null || page.isFinishing() || page.isDestroyed() || fm.isStateSaved() || fm.findFragmentByTag(TAG)!=null) return;
        BookDetailsPanel panel=new BookDetailsPanel();
        panel.book=book;
        panel.owner=DavAccount.get(page).id;
        fm.beginTransaction().add(panel,TAG).commitNow();
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setRetainInstance(true);
        app=getActivity().getApplicationContext();
        if(current()) {
            journal=CloudShelf.journal(app,owner);
            shelf=app.getSharedPreferences("books-v1",0);
        }
    }
    @Override public void onResume() {
        super.onResume();
        if(closed || !current() || journal==null) { close(); return; }
        host=getActivity().getWindow().getDecorView();
        host.addOnLayoutChangeListener(resize);
        DavAccount.prefs(app).registerOnSharedPreferenceChangeListener(watch);
        shelf.registerOnSharedPreferenceChangeListener(watch);
        journal.registerOnSharedPreferenceChangeListener(watch);
        resolve(Action.SHOW);
    }
    @Override public void onPause() {
        detach();
        super.onPause();
    }
    @Override public void onDestroy() { detach(); super.onDestroy(); }

    private boolean current() { return owner!=null && owner.equals(DavAccount.get(app).id); }
    private void detach() {
        if(host!=null) host.removeOnLayoutChangeListener(resize);
        host=null;
        main.removeCallbacks(reload);
        DavAccount.prefs(app).unregisterOnSharedPreferenceChangeListener(watch);
        if(shelf!=null) shelf.unregisterOnSharedPreferenceChangeListener(watch);
        if(journal!=null) journal.unregisterOnSharedPreferenceChangeListener(watch);
        if(resolving!=null) resolving.interrupt();
        resolving=null;
        releaseViews();
    }
    private void releaseViews() {
        if(checking!=null) checking.interrupt();
        checking=null;
        if(queue!=null) queue.unlisten(update);
        queue=null;
        downloading=false;
        if(scroll!=null) offset=scroll.getScrollY();
        scroll=null;
        if(dialog!=null) dialog.dismiss();
        dialog=null;
        stored=hint=task=fetch=null;
        include=null;
    }
    private void close() {
        closed=true;
        detach();
        FragmentManager fm=getFragmentManager();
        if(fm!=null && !fm.isDestroyed()) fm.beginTransaction().remove(this).commitAllowingStateLoss();
    }

    // Re-project before invoking any action. A synced choice can hide an
    // edition without deleting its catalogue, files or shelf metadata.
    private void resolve(Action action) {
        resolve(action,null);
    }
    private void resolve(Action action,ResumeTrail selectedTrail) {
        if(closed || !isResumed()) return;
        if(acting && action==Action.RESTORE) return;
        if(!current()) { close(); return; }
        main.removeCallbacks(reload);
        acting=action!=Action.SHOW;
        if(!acting) refreshAfterAction=false;
        if(fetch!=null) {
            fetch.setEnabled(action!=Action.INTRO);
            fetch.setText(action==Action.INTRO?"正在获取…":"从书源获取");
        }
        if(resolving!=null) resolving.interrupt();
        Book selected=book;
        resolving=new Thread(()->{
            Thread request=Thread.currentThread();
            Book found=null;
            for(Book candidate:CloudShelf.visible(app,new Books(app).list())) {
                if(candidate.id.equals(selected.id)) { found=candidate; break; }
            }
            Book fresh=found;
            boolean restored=action==Action.RESTORE && selectedTrail!=null && selectedTrail.restore(app,fresh);
            ResumeTrail trail=action==Action.SHOW?ResumeTrail.preview(app,owner,fresh):null;
            if(action==Action.INTRO && fresh!=null && fresh.online!=null && fresh.intro.isEmpty() &&
                    current() && !request.isInterrupted()) {
                try {
                    new Online(app).loadIntroduction(fresh);
                } catch(IOException | RuntimeException error) {
                    main.post(()->{
                        if(resolving==request && current() && isResumed() && !closed)
                            ((HomeActivity)getActivity()).message(error instanceof Online.Problem?
                                    error.getMessage():"暂时无法获取简介，请稍后重试");
                    });
                }
            }
            String source=action==Action.SHOW && fresh!=null?sourceName(fresh):"";
            if(!request.isInterrupted()) main.post(()->{
                if(resolving!=request || closed || !isResumed()) return;
                resolving=null;
                acting=false;
                HomeActivity page=(HomeActivity)getActivity();
                if(!current() || fresh==null || page.isFinishing() || page.isDestroyed()) { close(); return; }
                if(action==Action.INTRO) { resolve(Action.SHOW); return; }
                if(action==Action.RESTORE) {
                    if(!restored) page.message("进度或正文有变化，请重新确认");
                    resolve(Action.SHOW);
                    return;
                }
                if(action==Action.SHOW) {
                    book=fresh;
                    render(page,source,trail);
                    return;
                }
                if(fresh.cloud!=selected.cloud || (fresh.online!=null)!=(selected.online!=null) ||
                        fresh.online!=null && !fresh.online.catalog.equals(selected.online.catalog)) {
                    page.message("书架或目录已更新，请重新确认");
                    resolve(Action.SHOW);
                    return;
                }
                if(action==Action.INCLUDE) {
                    page.includeInRefresh(fresh,!SerialUpdates.included(app,fresh));
                    include.setChecked(SerialUpdates.included(app,fresh));
                    if(refreshAfterAction) resolve(Action.SHOW);
                    return;
                }
                close();
                switch(action) {
                    case COVER -> page.editCover(fresh);
                    case READ -> page.open(fresh);
                    case OFFLINE -> page.offline(fresh);
                    case REFRESH -> page.refreshCatalog(Collections.singletonList(fresh));
                }
            });
        },"details-shelf");
        resolving.start();
    }

    private String sourceName(Book b) {
        if(b.online!=null && !b.online.sourceName.isEmpty()) return b.online.sourceName;
        if(!b.id.startsWith("cloud://")) return "";
        try {
            String binding=b.online!=null?b.online.source:new JSONObject(
                    journal.getString("online:"+CloudShelf.id(b.id),"{}")).getJSONObject("binding").getString("source");
            for(SourceRule rule:Sources.load(app).rules.values())
                if(binding.equals(rule.binding())) return rule.item.name;
        } catch(IOException | JSONException unavailable) { /* Local source rules are optional. */ }
        return "";
    }

    private void render(HomeActivity p,String source,ResumeTrail trail) {
        releaseViews();
        Dialog d=dialog=new Dialog(p,android.R.style.Theme_Material_Light_Dialog_NoActionBar);
        d.getWindow().setBackgroundDrawable(p.fill(PAPER,22));
        d.setOnCancelListener(x->{ if(dialog==x) close(); });
        d.setCanceledOnTouchOutside(true);
        LinearLayout root=p.column(),head=p.row(),body=p.column();
        int pad=p.dp(p.getResources().getConfiguration().screenWidthDp<360?14:19);
        root.setPadding(pad,p.dp(4),pad,p.dp(15));
        d.setContentView(root);
        p.add(head,p.label("图书详情",19,INK,true),0,AUTO,1);
        head.addView(link(p,"关闭",this::close));
        root.addView(head,FULL,AUTO);
        ScrollView area=scroll=new ScrollView(p);
        area.addView(body,FULL,AUTO);
        p.add(root,area,FULL,AUTO,1);
        p.gap(body,6);
        header(p,body,source);
        p.gap(body,14);
        status(p,body);
        if(trail!=null) resumeCard(p,body,trail);
        if(!book.intro.isEmpty() || book.online!=null) {
            p.gap(body,16);
            LinearLayout description=p.row();
            p.add(description,p.label("简介",16,INK,true),0,AUTO,1);
            if(book.intro.isEmpty()) {
                fetch=link(p,"从书源获取",()->resolve(Action.INTRO));
                description.addView(fetch);
            }
            body.addView(description,FULL,AUTO);
            p.gap(body,7);
            TextView intro=p.label(book.intro.isEmpty()?"暂无简介":book.intro,15,SUB,false);
            intro.setLineSpacing(p.dp(4),1);
            body.addView(intro,FULL,AUTO);
        }
        p.gap(body,4);
        p.gap(root,13);
        LinearLayout actions=p.row();
        if(book.online!=null) {
            p.add(actions,p.button("离线阅读",false,()->resolve(Action.OFFLINE)),0,AUTO,1);
            p.gap(actions,10);
        }
        String title=book.cloudState==3?"选择进度":"在读".equals(ShelfView.state(book))?"继续阅读":"阅读";
        p.add(actions,p.button(title,true,()->resolve(Action.READ)),0,AUTO,1.2f);
        root.addView(actions,FULL,AUTO);
        d.show();
        fit(host.getWidth()>0?host.getWidth():p.getResources().getDisplayMetrics().widthPixels);
        if(offset>0) area.post(()->{ if(scroll==area) area.scrollTo(0,offset); });
        if(book.online!=null) {
            queue=OfflineQueue.get(app);
            queue.listen(update);
            check();
            downloadChanged();
        }
    }

    private void fit(int w) {
        if(dialog==null || w<=0) return;
        Page p=(Page)getActivity();
        dialog.getWindow().setLayout(Math.max(1,Math.min(w-p.dp(28),p.dp(492))),AUTO);
    }
    private TextView link(Page p,String title,Runnable action) {
        TextView label=p.label(title,14,GREEN,true);
        label.setGravity(Gravity.CENTER);
        label.setMinimumWidth(p.dp(48));
        label.setMinimumHeight(p.dp(46));
        p.action(label,null,action);
        return label;
    }

    private void header(HomeActivity p,LinearLayout body,String source) {
        LinearLayout row=p.row(),text=p.column();
        int width=p.dp(p.getResources().getConfiguration().screenWidthDp<360?74:88);
        FrameLayout cover=p.cover(book,false,true);
        row.addView(cover,width,Math.round(width*1.36f));
        p.gap(row,15);
        String type=ShelfView.type(book);
        if(book.online==null && !book.cloud) type+="  ·  "+book.format.toUpperCase(Locale.ROOT);
        TextView badge=p.label(type,13,GREEN,true);
        badge.setBackground(p.fill(SOFT,8));
        badge.setPadding(p.dp(8),p.dp(3),p.dp(8),p.dp(3));
        text.addView(badge,AUTO,AUTO);
        p.gap(text,7);
        text.addView(p.label(book.title,21,INK,true),FULL,AUTO);
        p.gap(text,4);
        text.addView(p.label(book.author.isEmpty()?"作者未知":book.author,15,SUB,false),FULL,AUTO);
        if(!source.isEmpty()) {
            p.gap(text,6);
            text.addView(p.label("书源  ·  "+source,14,SUB,false),FULL,AUTO);
        }
        if(book.kindle || book.cloud) {
            TextView edit=link(p,"更换封面",()->resolve(Action.COVER));
            edit.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            text.addView(edit,AUTO,AUTO);
        }
        p.add(row,text,0,AUTO,1);
        body.addView(row,FULL,AUTO);
    }

    private void status(HomeActivity p,LinearLayout body) {
        LinearLayout card=p.column();
        card.setBackground(p.fill(WHITE,16));
        card.setPadding(p.dp(14),p.dp(6),p.dp(14),p.dp(12));
        LinearLayout line=p.row();
        String state=ShelfView.state(book);
        if(book.cloudState==3) state+="  ·  进度待确认";
        else if(!book.cloud && book.percent>0) state+="  ·  "+book.percent+"%";
        TextView progress=p.label(state,16,GREEN,true);
        progress.setMinimumHeight(p.dp(44));
        p.add(line,progress,0,AUTO,1);
        if(book.online!=null) line.addView(link(p,"刷新目录",()->resolve(Action.REFRESH)));
        card.addView(line,FULL,AUTO);
        if(book.cloud) {
            card.addView(p.label("云端 · 尚未下载",15,INK,false),FULL,AUTO);
            p.gap(card,4);
            card.addView(p.label("打开后查看目录和进度",13,SUB,false),FULL,AUTO);
        } else {
            int unread=SerialUpdates.count(book);
            String chapters="共 "+book.count+" 章";
            if(book.lastOpened>0 || book.percent>0 || book.chapter>0) chapters="第 "+(book.chapter+1)+" 章  ·  "+chapters;
            if(unread>0) chapters+="  ·  "+unread+" 章更新";
            card.addView(p.label(chapters,15,INK,false),FULL,AUTO);
            p.gap(card,9);
            if(book.online==null) {
                card.addView(p.label(book.temporary?"临时缓存 · 可能自动清理":"已存本机 · 可离线阅读",14,SUB,false));
            } else {
                stored=p.label("正在检查本机正文…",14,INK,false);
                hint=p.label("",13,SUB,false);
                task=p.label("",14,GREEN,true);
                card.addView(stored,FULL,AUTO);
                p.gap(card,4);
                card.addView(hint,FULL,AUTO);
                card.addView(task,FULL,AUTO);
                p.gap(card,12);
                p.rule(card);
                include=new Switch(p);
                include.setText("参与整架刷新");
                include.setTextSize(15);
                include.setTextColor(INK);
                include.setMinimumHeight(p.dp(46));
                include.setSwitchPadding(p.dp(10));
                int[][] states={{android.R.attr.state_checked},{}};
                include.setThumbTintList(new ColorStateList(states,new int[]{GREEN,SUB}));
                include.setTrackTintList(new ColorStateList(states,new int[]{0xff9ecbb4,LINE}));
                include.setChecked(SerialUpdates.included(p,book));
                include.setOnClickListener(v->{
                    include.setChecked(SerialUpdates.included(p,book));
                    resolve(Action.INCLUDE);
                });
                card.addView(include,FULL,AUTO);
            }
        }
        body.addView(card,FULL,AUTO);
    }

    private void resumeCard(HomeActivity p,LinearLayout body,ResumeTrail trail) {
        p.gap(body,14);
        LinearLayout card=p.column();
        card.setBackground(p.fill(WHITE,16));
        card.setPadding(p.dp(14),p.dp(13),p.dp(14),p.dp(14));
        LinearLayout head=p.row();
        p.add(head,p.label("续读",16,INK,true),0,AUTO,1);
        head.addView(p.label(trail.heading,14,GREEN,true));
        card.addView(head,FULL,AUTO);
        p.gap(card,8);
        card.addView(p.label(trail.title,15,INK,true),FULL,AUTO);
        if(!trail.text.isEmpty()) {
            p.gap(card,4);
            card.addView(p.label(trail.text,14,SUB,false),FULL,AUTO);
        }
        if(!trail.quote.isEmpty()) {
            p.gap(card,10);
            TextView quote=p.label("附近划线  ·  "+trail.quote,14,GREEN,false);
            quote.setMaxLines(3);
            quote.setEllipsize(android.text.TextUtils.TruncateAt.END);
            card.addView(quote,FULL,AUTO);
        }
        if(!trail.otherTitle.isEmpty()) {
            p.gap(card,12);
            p.rule(card);
            p.gap(card,10);
            card.addView(p.label(trail.otherTitle,14,INK,true),FULL,AUTO);
            p.gap(card,4);
            card.addView(p.label(trail.otherText,14,SUB,false),FULL,AUTO);
            if(!trail.button.isEmpty()) {
                p.gap(card,10);
                card.addView(p.button(trail.button,false,()->resolve(Action.RESTORE,trail)),FULL,AUTO);
            }
        }
        body.addView(card,FULL,AUTO);
    }

    private void check() {
        if(checking!=null) checking.interrupt();
        Book b=book;
        checking=new Thread(()->{
            Thread request=Thread.currentThread();
            try {
                Status s=OfflineCheck.scan(app,b,b.chapter,false,LIMIT);
                main.post(()->{
                    if(checking!=request || closed || !current()) return;
                    checking=null;
                    if(!s.error.isEmpty()) {
                        stored.setText(s.error);
                        hint.setText("可在离线阅读中重新检查");
                        return;
                    }
                    String result=s.complete?"正文已存 "+s.ready+" / "+s.total+" 章":
                            "抽查 "+s.checked+" 章，已存 "+s.ready+" 章";
                    if(s.broken>0) result+="  ·  "+s.broken+" 章损坏";
                    stored.setText(result);
                    hint.setText(s.complete?"仅检查正文，插图请在离线阅读中检查":"从当前章起抽查正文，完整检查请点离线阅读");
                });
            } catch(InterruptedIOException ignored) {}
        },"details-offline");
        checking.start();
    }

    private void downloadChanged() {
        if(queue==null || task==null || !current()) return;
        boolean active=false;
        StringBuilder label=new StringBuilder();
        for(OfflineQueue.Task row:queue.list()) {
            if(!row.bookId.equals(book.id)) continue;
            String name=switch(row.state) {
                case "running" -> "下载中";
                case "queued" -> "等待下载";
                case "paused" -> "下载已暂停";
                case "failed" -> "下载失败";
                default -> "";
            };
            if(name.isEmpty()) continue;
            active|=row.state.equals("running") || row.state.equals("queued");
            if(label.length()>0) label.append('\n');
            if(row.updates) label.append("新章");
            label.append(name).append("  ").append(row.done).append(" / ").append(row.total);
            if(row.missing>0) label.append("  ·  缺图 ").append(row.missing).append(" 处");
        }
        task.setVisibility(label.length()==0?View.GONE:View.VISIBLE);
        task.setText(label);
        if(!active && downloading) check();
        downloading=active;
    }
}
