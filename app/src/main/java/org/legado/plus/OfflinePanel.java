// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Activity;
import android.app.Application.ActivityLifecycleCallbacks;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import java.util.concurrent.Future;
import org.legado.plus.Books.Book;
import org.legado.plus.OfflineCheck.Status;
import org.legado.plus.OfflineQueue.Task;
import static org.legado.plus.Page.*;

/** A read-only device check until the reader explicitly chooses a repair. */
final class OfflinePanel extends Dialog implements ActivityLifecycleCallbacks {
    private final Page p;
    private final Book book;
    private final ReaderContents.Choose choose;
    private final int current,pad;
    private final OfflineQueue queue;
    private final Runnable update=this::taskChanged;
    private final LinearLayout root,body,buttons;
    private final TextView heading,caption,stored,absent,damaged,art,notice,progressText;
    private final ProgressBar progress;
    private Future<?> scan;
    private Status status;
    private boolean running,listing,shown;
    private String controls="";
    private Task task;

    static OfflinePanel open(Page owner,Book book,int current,ReaderContents.Choose choose) {
        OfflinePanel dialog=new OfflinePanel(owner,book,current,choose);
        dialog.show();
        int width=owner.getResources().getDisplayMetrics().widthPixels;
        dialog.getWindow().setLayout(Math.min(width-owner.dp(28),owner.dp(514)),AUTO);
        return dialog;
    }

    private OfflinePanel(Page owner,Book selected,int chapter,ReaderContents.Choose jump) {
        super(owner,android.R.style.Theme_Material_Light_Dialog_NoActionBar);
        p=owner; book=selected; choose=jump;
        current=Math.max(0,Math.min(chapter,book.count-1));
        queue=OfflineQueue.get(p);
        pad=p.dp(p.getResources().getConfiguration().screenWidthDp<360?14:20);
        getWindow().setBackgroundDrawable(p.fill(PAPER,22));
        setCanceledOnTouchOutside(true);
        root=p.column();
        setContentView(root);
        LinearLayout head=p.row();
        head.setPadding(pad,p.dp(4),pad,p.dp(4));
        p.add(head,p.line("离线阅读",19,INK,true),0,AUTO,1);
        head.addView(link("重新检查",this::restart));
        p.gap(head,14);
        head.addView(link("关闭",this::dismiss));
        root.addView(head,FULL,AUTO);
        p.rule(root);
        ScrollView scroll=new ScrollView(p);
        root.addView(scroll,FULL,AUTO);
        body=p.column();
        scroll.addView(body,FULL,AUTO);
        body.setPadding(pad,p.dp(4),pad,p.dp(16));
        LinearLayout title=p.row();
        p.add(title,p.line(book.title,17,INK,true),0,AUTO,1);
        p.gap(title,8);
        title.addView(link("导出书籍",()->{
            dismiss();
            ExportPanel.open(p,book);
        }));
        body.addView(title,FULL,AUTO);
        p.gap(body,6);
        LinearLayout card=p.column();
        card.setBackground(p.fill(WHITE,16));
        card.setPadding(p.dp(16),p.dp(16),p.dp(16),p.dp(14));
        body.addView(card,FULL,AUTO);
        caption=p.label("",14,SUB,false);
        card.addView(caption);
        p.gap(card,4);
        heading=p.label("",24,GREEN,true);
        card.addView(heading);
        p.gap(card,12);
        p.rule(card);
        p.gap(card,12);
        LinearLayout metrics=p.row();
        stored=metric(metrics,"已存");
        absent=metric(metrics,"未存");
        damaged=metric(metrics,"损坏");
        card.addView(metrics,FULL,AUTO);
        art=p.label("",14,SUB,false);
        art.setPadding(0,p.dp(12),0,0);
        card.addView(art);
        p.gap(body,12);
        progressText=p.label("",14,SUB,false);
        body.addView(progressText,FULL,AUTO);
        progress=new ProgressBar(p,null,android.R.attr.progressBarStyleHorizontal);
        progress.setProgressTintList(ColorStateList.valueOf(GREEN));
        progress.setProgressBackgroundTintList(ColorStateList.valueOf(SOFT));
        body.addView(progress,FULL,p.dp(16));
        notice=p.label("",14,0xffa4421f,false);
        notice.setPadding(0,p.dp(6),0,0);
        body.addView(notice);
        buttons=p.column();
        body.addView(buttons,FULL,AUTO);
    }

    private TextView link(String title,Runnable action) {
        TextView v=p.line(title,14,GREEN,true);
        v.setMinimumHeight(p.dp(46));
        v.setMinimumWidth(p.dp(42));
        v.setGravity(Gravity.CENTER);
        p.action(v,null,action);
        return v;
    }
    private TextView metric(LinearLayout row,String label) {
        LinearLayout col=p.column();
        p.add(row,col,0,AUTO,1);
        col.addView(p.line(label,13,SUB,false));
        p.gap(col,4);
        TextView value=p.line("—",17,INK,true);
        col.addView(value);
        return value;
    }

    @Override protected void onStart() {
        super.onStart();
        shown=true;
        p.getApplication().registerActivityLifecycleCallbacks(this);
        queue.listen(update);
        taskChanged();
        restart();
    }
    @Override protected void onStop() {
        shown=false;
        p.getApplication().unregisterActivityLifecycleCallbacks(this);
        queue.unlisten(update);
        if(scan!=null) scan.cancel(true);
        super.onStop();
    }
    @Override public void onActivityPaused(Activity a) { if(a==p) dismiss(); }
    @Override public void onActivityDestroyed(Activity a) { if(a==p) dismiss(); }
    @Override public void onActivityCreated(Activity a,Bundle state) {}
    @Override public void onActivityStarted(Activity a) {}
    @Override public void onActivityStopped(Activity a) {}
    @Override public void onActivityResumed(Activity a) {}
    @Override public void onActivitySaveInstanceState(Activity a,Bundle state) {}

    private void restart() {
        if(scan!=null) scan.cancel(true);
        status=null;
        if(listing) back();
        render();
        scan=OfflineCheck.start(p,book,current,true,s->{
            if(!shown) return;
            status=s;
            render();
        });
    }
    private void taskChanged() {
        if(!shown) return;
        boolean was=running;
        task=null;
        for(Task t:queue.list()) if(book.id.equals(t.id)) { task=t; break; }
        running=task!=null && (task.state.equals("queued") || task.state.equals("running"));
        if(was && !running) restart();
        else render();
    }
    private void pair(String left,Runnable primary,String right,Runnable secondary) {
        p.gap(buttons,10);
        LinearLayout line=p.row();
        p.add(line,p.button(left,true,primary),0,AUTO,1);
        if(right!=null) {
            p.gap(line,10);
            p.add(line,p.button(right,false,secondary),0,AUTO,1);
        }
        buttons.addView(line,FULL,AUTO);
    }
    private void repair(String mode) {
        if(!queue.repair(book,status,mode)) {
            p.message("任务或目录已变动，请重新检查");
            restart();
            return;
        }
        // The worker may finish before the throttled queue callback runs.
        running=true;
        taskChanged();
    }
    private void resumeTask() {
        queue.resume(book.id);
        running=true;
        taskChanged();
    }
    private void render() {
        if(listing) return;
        Status s=status;
        boolean valid=s!=null && s.error.isEmpty();
        boolean done=valid && s.complete;
        String from="从第 "+(current+1)+" 章起";
        caption.setText(from+"   ·   全书 "+book.count+" 章");
        if(!valid) heading.setText(s==null?"正在检查…":"检查中断");
        else if(s.continuous==0) heading.setText(s.damaged(current)?"当前章已损坏":"当前章未下载");
        else {
            boolean more=s.continuous<book.count-current && !s.checked(current+s.continuous);
            heading.setText((more?"至少可连读 ":"可连读 ")+s.continuous+" 章");
        }
        stored.setText(valid?String.valueOf(s.ready):"—");
        absent.setText(valid?String.valueOf(s.missing):"—");
        damaged.setText(valid?String.valueOf(s.broken):"—");
        damaged.setTextColor(valid && s.broken>0?0xffa4421f:INK);
        String detail="";
        if(valid) {
            if(s.missingImages>0) detail=s.imageChapters+" 章缺 "+s.missingImages+" 处插图";
            if(s.limited>0) detail+="（"+s.limited+" 处超限）";
            if(s.unknown>0) detail+=(detail.isEmpty()?"":"\n")+s.unknown+" 章图文信息待核对";
            if(done && s.ready>0 && detail.isEmpty()) detail="已存章节未发现缺图";
        }
        art.setText(detail);
        art.setVisibility(detail.isEmpty()?View.GONE:View.VISIBLE);
        progress.setVisibility((!done && (s==null || valid)) || running ? View.VISIBLE:View.GONE);
        String alert=s==null?"":s.error;
        if(running) {
            progress.setMax(task.total); progress.setProgress(task.done);
            progressText.setText((task.state.equals("queued")?"等待下载":task.artwork?"正在补图":"正在下载")
                +"   "+task.done+" / "+task.total+" 章");
        } else {
            progress.setMax(book.count); progress.setProgress(s==null?0:s.checked);
            progressText.setText(done?"已检查本机缓存，补齐时才会联网":
                !alert.isEmpty()?"检查没有更改书籍或阅读位置":"本机检查   "+(s==null?0:s.checked)+" / "+book.count+" 章");
            if(task!=null && task.state.equals("failed") && done &&
                    (s.missing+s.broken>0 || s.needsArt())) alert=task.error;
            if(task!=null && task.state.equals("paused") && done)
                progressText.setText("已暂停   "+task.done+" / "+task.total+" 章");
        }
        notice.setText(alert);
        notice.setVisibility(alert.isEmpty()?View.GONE:View.VISIBLE);
        // Keep touch targets attached during progress ticks and unrelated tasks.
        boolean paused=task!=null && task.state.equals("paused");
        boolean ahead=valid && s.needsText(10) && (current>0 || book.count>10);
        boolean all=done && s.ready<book.count;
        boolean find=done && choose!=null && s.ready>0;
        String layout=running?"running":!valid?"checking":paused?"paused"+find:
                "idle:"+ahead+":"+all+":"+find+":"+(done && s.needsArt()?s.unknown>0?"verify":"art":"");
        if(layout.equals(controls)) return;
        controls=layout;
        buttons.removeAllViews();
        if(running) {
            pair("暂停下载",()->queue.pause(book.id),"取消下载",()->queue.cancel(book.id));
            return;
        }
        if(!valid) return;
        if(paused) {
            pair("继续下载",this::resumeTask,"取消下载",()->queue.cancel(book.id));
        } else {
            if(ahead) {
                int last=Math.min(current+10,book.count);
                String range=last==current+1?"补齐当前章":"补齐 "+(current+1)+"–"+last+" 章";
                pair(range,()->repair("ahead"),all?"补齐整本":null,()->repair("all"));
            } else if(all) pair("补齐整本",()->repair("all"),null,null);
            if(done && s.needsArt()) {
                p.gap(buttons,10);
                buttons.addView(p.button(s.unknown>0?"核对图文并补齐":"只补插图",!all,()->repair("art")),FULL,AUTO);
            }
        }
        if(find) {
            p.gap(buttons,10);
            buttons.addView(p.button("查看已存章节",false,this::chapters),FULL,AUTO);
        }
    }

    // Bind only the visible titles. Keep the real book indices across gaps.
    private void chapters() {
        if(status==null || !status.complete || status.ready==0) return;
        int[] entries=new int[status.ready];
        int first=0;
        for(int i=0,at=status.nextReadable(0);at>=0;i++,at=status.nextReadable(at+1)) {
            entries[i]=at;
            if(at<=current) first=i;
        }
        java.util.List<String> titles;
        try { titles=book.online.titles(); } // Already loaded by the completed check.
        catch(java.io.IOException stale) { restart(); return; }
        listing=true;
        root.getChildAt(2).setVisibility(View.GONE);
        LinearLayout panel=p.column();
        panel.addView(link("返回检查结果",this::back),FULL,AUTO);
        ListView list=new ListView(p);
        list.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return entries.length; }
            @Override public Integer getItem(int i) { return entries[i]; }
            @Override public long getItemId(int i) { return entries[i]; }
            @Override public View getView(int i,View recycled,ViewGroup parent) {
                int at=entries[i];
                TextView label=recycled==null?p.line("",15,INK,false):(TextView)recycled;
                label.setMinimumHeight(p.dp(48)); label.setPadding(pad,0,pad,0);
                label.setText((at+1)+"    "+titles.get(at));
                label.setTextColor(at==current?GREEN:INK);
                return label;
            }
        });
        list.setOnItemClickListener((l,v,i,id)->{
            if(status==null || !status.currentFor(p,book)) {
                p.message("书架或目录已更新，请重新检查");
                restart();
                return;
            }
            dismiss();
            choose.jump(entries[i],"");
        });
        panel.addView(list,FULL,Math.min(p.dp(50)*entries.length,p.getResources().getDisplayMetrics().heightPixels/2));
        root.addView(panel,FULL,AUTO);
        list.setSelection(Math.max(0,first-1));
    }
    private void back() {
        listing=false;
        root.removeViewAt(3);
        root.getChildAt(2).setVisibility(View.VISIBLE);
        render();
    }
    @Override public void onBackPressed() {
        if(listing) back(); else super.onBackPressed();
    }
}
