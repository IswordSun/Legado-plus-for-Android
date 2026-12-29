// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Dialog;
import android.content.res.ColorStateList;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.util.ArrayList;
import java.util.List;
import org.legado.plus.Books.Book;
import org.legado.plus.OfflineQueue.Task;
import static org.legado.plus.Page.*;

/** The reader keeps its current selection and position while the queue works. */
final class DownloadPanel extends Dialog {
    private final Page p;
    private Book book;
    private int current;
    private final int pad;
    private final OfflineQueue queue;
    private final Runnable update=this::refresh;
    private final LinearLayout root;
    private Tasks adapter;
    private TextView choose;
    private boolean watching;

    static DownloadPanel open(Page p,Book book,int current) {
        DownloadPanel dialog=new DownloadPanel(p,book,current);
        dialog.show();
        int width=p.getResources().getDisplayMetrics().widthPixels;
        dialog.getWindow().setLayout(Math.min(width-p.dp(28),p.dp(514)),AUTO);
        return dialog;
    }

    private DownloadPanel(Page owner,Book selected,int chapter) {
        super(owner,Page.dialogTheme);
        p=owner;
        book=selected;
        current=chapter;
        pad=p.dp(p.getResources().getConfiguration().screenWidthDp<360?14:20);
        queue=OfflineQueue.get(p);
        Window window=getWindow();
        window.setBackgroundDrawable(p.fill(PAPER,22));
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        setCanceledOnTouchOutside(true);
        root=p.column();
        setContentView(root);
        if(book!=null && queue.list().stream().noneMatch(t->t.bookId.equals(book.id))) ranges();
        else tasks();
    }

    private void stopWatching() {
        if(watching) queue.unlisten(update);
        watching=false;
        adapter=null;
    }
    @Override protected void onStop() {
        stopWatching();
        super.onStop();
    }

    private TextView link(String text,Runnable action) {
        TextView button=p.line(text,14,GREEN,true);
        button.setGravity(Gravity.CENTER);
        button.setMinimumWidth(p.dp(44));
        button.setMinimumHeight(p.dp(46));
        p.action(button,null,action);
        return button;
    }
    private void title(String text,boolean form) {
        root.removeAllViews();
        LinearLayout bar=p.row();
        bar.setPadding(pad,p.dp(5),pad,p.dp(4));
        p.add(bar,p.line(text,19,INK,true),0,AUTO,1);
        if(!form && book!=null) {
            bar.addView(link("检查缓存",this::inspect));
            p.gap(bar,14);
        }
        if(form) {
            bar.addView(link("下载任务",this::tasks));
            p.gap(bar,14);
        }
        bar.addView(link("关闭",this::dismiss));
        root.addView(bar,FULL,AUTO);
        p.rule(root);
    }

    private record Range(String label,int first,int last) {}
    private EditText number(String name,int value) {
        EditText input=new EditText(p);
        input.setContentDescription(name);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(5)});
        input.setTextColor(INK);
        input.setTextSize(16);
        input.setGravity(Gravity.CENTER);
        input.setBackground(p.fill(SOFT,12));
        input.setMinHeight(p.dp(46));
        input.setSelectAllOnFocus(true);
        input.setText(String.valueOf(value));
        return input;
    }

    private void inspect() {
        OfflinePanel.open(p,book,current,null);
    }

    private void ranges() {
        stopWatching();
        title("离线下载",true);
        LinearLayout form=p.column();
        form.setPadding(pad,p.dp(14),pad,p.dp(16));
        ScrollView scroll=new ScrollView(p);
        scroll.addView(form,FULL,AUTO);
        root.addView(scroll,FULL,AUTO);
        LinearLayout identity=p.row();
        p.add(identity,p.line(book.title,17,INK,true),0,AUTO,1);
        identity.addView(link("检查缓存",this::inspect));
        form.addView(identity,FULL,AUTO);
        p.gap(form,5);
        form.addView(p.line("当前第 "+(current+1)+" 章   ·   共 "+book.count+" 章",14,SUB,false));
        p.gap(form,10);

        List<Range> options=new ArrayList<>();
        options.add(new Range("整本书",0,book.count-1));
        for(int n:new int[]{10,30,100})
            if(current+n<book.count) options.add(new Range("从当前章起 "+n+" 章",current,current+n-1));
        if(current>0) options.add(new Range("从当前章到末章",current,book.count-1));
        if(book.count>1) options.add(new Range("指定范围",-1,-1));

        RadioGroup group=new RadioGroup(p);
        group.setOrientation(LinearLayout.VERTICAL);
        form.addView(group,FULL,AUTO);
        LinearLayout custom=p.row();
        EditText start=number("起始章",current+1),end=number("结束章",book.count);
        start.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        end.setImeOptions(EditorInfo.IME_ACTION_DONE);
        p.add(custom,start,0,AUTO,1);
        p.gap(custom,12);
        custom.addView(p.label("至",15,SUB,false));
        p.gap(custom,12);
        p.add(custom,end,0,AUTO,1);
        form.addView(custom,FULL,AUTO);
        p.gap(form,12);
        TextView summary=p.label("",14,SUB,false);
        form.addView(summary);
        p.gap(form,12);
        for(Range r:options) {
            RadioButton item=new RadioButton(p);
            item.setId(View.generateViewId());
            item.setButtonTintList(ColorStateList.valueOf(GREEN));
            item.setTextColor(INK);
            item.setTextSize(15);
            item.setText(r.label());
            item.setMinHeight(p.dp(45));
            group.addView(item,FULL,AUTO);
        }
        group.setOnCheckedChangeListener((g,id)->{
            Range range=options.get(g.indexOfChild(g.findViewById(id)));
            custom.setVisibility(range.first()<0?View.VISIBLE:View.GONE);
            summary.setTextColor(SUB);
            summary.setText(range.first()<0?"输入 1 到 "+book.count+" 之间的章节序号":
                    span(range.first(),range.last())+"   ·   共 "+(range.last()-range.first()+1)+" 章");
        });
        group.check(group.getChildAt(book.count-current>10 || current>0?1:0).getId());
        TextView submit=p.button("开始下载",true,()->{
            Range range=options.get(group.indexOfChild(group.findViewById(group.getCheckedRadioButtonId())));
            int first=range.first(),last=range.last();
            if(first<0) {
                try {
                    first=Integer.parseInt(start.getText().toString())-1;
                    last=Integer.parseInt(end.getText().toString())-1;
                } catch(NumberFormatException e) { first=-1; }
                if(first<0 || first>last || last>=book.count) {
                    summary.setTextColor(Page.ERROR);
                    summary.setText("请输入有效的起止章节，范围为 1 到 "+book.count);
                    return;
                }
            }
            if(queue.enqueue(book,first,last)) tasks();
            else p.message("未能加入下载，请检查书架和已有任务");
        });
        form.addView(submit,FULL,AUTO);
        end.setOnEditorActionListener((v,id,event)->id==EditorInfo.IME_ACTION_DONE && submit.performClick());
    }

    private void replaceRange(Task task) {
        // The old catalogue may no longer contain one of the requested chapters.
        // Don't replace the failed task until the user confirms the new range.
        Book latest=new Books(p).local(task.id);
        if(latest==null || latest.online==null) {
            p.message("请先重新加入书架");
            return;
        }
        if(book==null || !book.id.equals(task.id) || !book.online.catalog.equals(latest.online.catalog))
            current=latest.chapter;
        book=latest;
        ranges();
    }

    private void tasks() {
        if(root.getWindowToken()!=null)
            p.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(root.getWindowToken(),0);
        title("下载任务",false);
        ListView list=new ListView(p);
        list.setDivider(null);
        list.setItemsCanFocus(true);
        list.setPadding(pad,p.dp(8),pad,p.dp(8));
        list.setClipToPadding(false);
        TextView empty=p.label("还没有下载任务\n打开在线书籍，选择「离线下载」",15,SUB,false);
        empty.setPadding(pad,p.dp(26),pad,p.dp(30));
        empty.setGravity(Gravity.CENTER);
        empty.setLineSpacing(p.dp(5),1);
        root.addView(empty,FULL,AUTO);
        list.setEmptyView(empty);
        adapter=new Tasks();
        list.setAdapter(adapter);
        p.add(root,list,FULL,AUTO,1);
        choose=p.button("选择下载范围",false,this::ranges);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(FULL,AUTO);
        lp.setMargins(pad,0,pad,p.dp(14));
        root.addView(choose,lp);
        watching=true;
        queue.listen(update);
        refresh();
    }

    private void refresh() {
        if(!watching) return;
        List<Task> rows=new ArrayList<>(queue.list());
        boolean editable=true;
        if(book!=null) {
            // Keep this book's entries together, but an update never owns the range picker.
            rows.sort((a,b)->Boolean.compare(!a.bookId.equals(book.id),!b.bookId.equals(book.id)));
            for(Task t:rows) if(!t.updates && t.bookId.equals(book.id))
                editable="done".equals(t.state) || "cancelled".equals(t.state);
        }
        choose.setVisibility(book!=null && editable?View.VISIBLE:View.GONE);
        adapter.rows=rows;
        adapter.notifyDataSetChanged();
    }

    private static String span(int first,int last) {
        return "第 "+(first+1)+(first==last?"":"–"+(last+1))+" 章";
    }

    private final class Tasks extends BaseAdapter {
        List<Task> rows=new ArrayList<>();
        @Override public int getCount() { return rows.size(); }
        @Override public Task getItem(int i) { return rows.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i,View recycled,ViewGroup parent) {
            TaskRow holder=recycled==null?new TaskRow():(TaskRow)recycled.getTag();
            holder.bind(rows.get(i));
            return holder.container;
        }
    }

    static void resumeWithLogin(Page p,Book book,Task task,boolean fromContents) {
        OfflineQueue.Challenge challenge=OfflineQueue.get(p).challenge(task);
        if(challenge==null) {
            p.message("下载任务已变化，请重试");
            return;
        }
        SourceSessions.LoginRequired login=challenge.login();
        Resume action=new Resume(task,book==null?null:book.id,challenge.catalog(),fromContents);
        p.loginThen(login,ok->action.resume(p,login,ok),action);
    }

    record Resume(Task task,String selected,String catalog,boolean fromContents) implements Page.LoginAction {
        public void resume(Page host,SourceSessions.LoginRequired login,boolean ok) {
            if(ok && !OfflineQueue.get(host).resumeAfterLogin(task,login,catalog))
                host.message("下载任务已变化，请重试");
            if(host instanceof HomeActivity home) {
                Book current=selected==null?null:new Books(home).local(selected);
                home.downloads(current!=null && current.online!=null?current:null);
            } else if(host instanceof BookActivity reader) reader.restoreDownloads(selected,fromContents);
        }
    }

    private final class TaskRow {
        final LinearLayout container=p.column(), card=p.column(), actions=p.row();
        final TextView name=p.line("",16,INK,true), state=p.line("",13,GREEN,true),
                source=p.line("",13,SUB,false), counts=p.line("",13,SUB,false), percent=p.line("",14,GREEN,true),
                warning=p.label("",13,Page.ERROR,false);
        final ProgressBar progress=new ProgressBar(p,null,android.R.attr.progressBarStyleHorizontal);
        TaskRow() {
            container.setTag(this);
            p.gap(container,6);
            container.addView(card,FULL,AUTO);
            p.gap(container,6);
            card.setBackground(p.fill(WHITE,16));
            card.setPadding(p.dp(14),p.dp(14),p.dp(14),p.dp(12));
            LinearLayout head=p.row(),line=p.row();
            p.add(head,name,0,AUTO,1);
            p.gap(head,10);
            head.addView(state);
            card.addView(head,FULL,AUTO);
            source.setPadding(0,p.dp(4),0,0);
            card.addView(source,FULL,AUTO);
            p.gap(card,8);
            p.add(line,counts,0,AUTO,1);
            line.addView(percent);
            card.addView(line,FULL,AUTO);
            progress.setProgressTintList(ColorStateList.valueOf(GREEN));
            progress.setProgressBackgroundTintList(ColorStateList.valueOf(SOFT));
            card.addView(progress,FULL,p.dp(18));
            warning.setMaxLines(3);
            warning.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(warning,FULL,AUTO);
            p.gap(card,6);
            card.addView(actions,FULL,AUTO);
        }
        private void button(Task task,String text,boolean main,Runnable fn) {
            TextView b=p.button(text,main,fn);
            b.setContentDescription(task.title+(task.updates?"，新章，":"，")+text);
            b.setPadding(p.dp(4),p.dp(9),p.dp(4),p.dp(9));
            b.setSingleLine();
            b.setAutoSizeTextTypeUniformWithConfiguration(10,14,1,android.util.TypedValue.COMPLEX_UNIT_SP);
            b.setMinHeight(p.dp(43));
            if(actions.getChildCount()>0) p.gap(actions,10);
            p.add(actions,b,0,AUTO,1);
        }
        private String lastId,lastState;
        void bind(Task t) {
            name.setText(t.title);
            source.setText(t.sourceName);
            source.setVisibility(source.length()==0?View.GONE:View.VISIBLE);
            boolean locked=!t.loginVersion.isEmpty();
            boolean repair="failed".equals(t.state) && t.done==t.total && t.missing>0;
            String label=switch(t.state) {
                case "queued" -> "等待下载";
                case "running" -> "下载中";
                case "paused" -> "已暂停";
                case "failed" -> locked?"等待登录":repair?"待补图":"未完成";
                case "cancelled" -> "已取消";
                default -> "已完成";
            };
            state.setText(label);
            state.setTextColor("failed".equals(t.state)?Page.ERROR:GREEN);
            String scope=t.updates?"未读新章":t.artwork?"图文修复":span(t.first,t.last)+"   ·   正文";
            counts.setText(t.total==0?"当前没有未读新章":scope+" "+t.done+" / "+t.total+" 章");
            percent.setText(t.total==0?"":t.done==t.total && !"done".equals(t.state)
                    ? (t.artwork?"待修复":"正文已存") : (100L*t.done/t.total)+"%");
            progress.setMax(Math.max(1,t.total));
            progress.setProgress(t.total==0?1:t.done);
            String info=t.failed>0?t.failed+" 章失败":"";
            if(t.missing>0) info+=(info.isEmpty()?"":" · ")+"缺 "+t.missing+" 处插图";
            if(!t.error.isEmpty()) info+=(info.isEmpty()?"":repair?" · ":"\n")+t.error;
            boolean finished="done".equals(t.state) || "cancelled".equals(t.state);
            if(finished) info="清除记录会保留书籍和已下载章节";
            warning.setTextColor(finished?SUB:Page.ERROR);
            warning.setText(info);
            warning.setVisibility(info.isEmpty()?View.GONE:View.VISIBLE);
            if(label.equals(lastState) && t.key.equals(lastId)) return;
            lastState=label;
            lastId=t.key;
            actions.removeAllViews();
            if("done".equals(t.state) || "cancelled".equals(t.state)) {
                button(t,"清除记录",false,()->queue.removeTask(t.id));
                if("cancelled".equals(t.state)) button(t,"继续下载",true,()->queue.resume(t.id));
            } else if("failed".equals(t.state)) {
                button(t,"清除记录",false,()->queue.removeTask(t.id));
                if(!t.updates) button(t,"更换范围",false,()->replaceRange(t));
                button(t,repair && !t.updates?"补图":"重试",!locked,()->queue.resume(t.id));
                if(locked) button(t,"登录续传",true,()->resumeWithLogin(p,book,t,false));
            } else {
                button(t,"取消下载",false,()->queue.cancel(t.id));
                if("paused".equals(t.state)) button(t,"继续",true,()->queue.resume(t.id));
                else button(t,"暂停",true,()->queue.pause(t.id));
            }
        }
    }
}
