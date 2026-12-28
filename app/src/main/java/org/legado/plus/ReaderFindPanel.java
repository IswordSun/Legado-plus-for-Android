// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.os.Build;
import android.text.Editable;
import android.text.InputFilter;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import static org.legado.plus.Page.*;

/** ReaderFind owns the scan across dialog lifetimes. Publish appended hits in batches. */
final class ReaderFindPanel {
    interface Actions {
        void start(String query);
        void stop();
        void resume();
        void choose(int index);
        void close();
    }

    private final BookActivity page;
    private final ReaderFind scan;
    private final List<String> titles;
    private final Actions actions;
    private final Dialog dialog;
    private final EditText field;
    private final TextView button,summary,empty;
    private final ProgressBar progress;
    private final ListView list;
    private final Results adapter=new Results();
    private final List<ReaderFind.Hit> rows=new ArrayList<>();
    private final Runnable update=this::render;
    private boolean closed,pending,busy;
    private int selected;
    private int panelHeight;

    ReaderFindPanel(BookActivity page,ReaderFind scan,List<String> titles,int selected,Actions actions) {
        this.page=page;
        this.scan=scan;
        this.titles=titles;
        this.selected=selected;
        this.actions=actions;
        dialog=new Dialog(page,android.R.style.Theme_Material_Light_Dialog_NoActionBar);
        dialog.getWindow().setBackgroundDrawable(page.fill(PAPER,22));
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE |
                (scan.query.isEmpty()?WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE:
                        WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN));
        dialog.setOnCancelListener(d->close());
        var config=page.getResources().getConfiguration();
        boolean wide=config.screenHeightDp<420 && config.screenWidthDp>=490 && config.fontScale<1.4f;
        LinearLayout root=page.column(),head=page.row(),bar=wide?head:page.row();
        root.setPadding(page.dp(16),page.dp(wide?10:5),page.dp(16),page.dp(10));
        root.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        if(Build.VERSION.SDK_INT>=29) root.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        page.add(head,page.line("全书查找",wide?16:19,INK,true),wide?AUTO:0,AUTO,wide?0:1);
        if(wide) page.gap(head,12);
        field=new EditText(page);
        field.setSingleLine();
        field.setSaveEnabled(false);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(ReaderFind.MAX_QUERY)});
        field.setHint("输入要查找的内容");
        field.setHintTextColor(SUB);
        field.setTextColor(INK);
        field.setTextSize(16);
        field.setBackground(page.fill(SOFT,14));
        field.setMinHeight(page.dp(48));
        field.setPadding(page.dp(12),page.dp(7),page.dp(12),page.dp(7));
        field.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI |
                EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        field.setOnEditorActionListener((v,id,key)->{
            if(id!=EditorInfo.IME_ACTION_SEARCH && (key==null || key.getKeyCode()!=KeyEvent.KEYCODE_ENTER)) return false;
            if(!scan.running && (key==null || key.getAction()==KeyEvent.ACTION_UP)) submit();
            return true;
        });
        page.add(bar,field,0,AUTO,1);
        page.gap(bar,8);
        button=page.button("查找",true,this::submit);
        button.setMinWidth(page.dp(64));
        bar.addView(button,AUTO,AUTO);
        input(scan.query);
        field.addTextChangedListener(new TextWatcher(){
            @Override public void onTextChanged(CharSequence s,int start,int before,int count) {}
            @Override public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
            @Override public void afterTextChanged(Editable s) { updateButton(); }
        });
        TextView close=page.label("关闭",15,GREEN,true);
        close.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        close.setMinWidth(page.dp(48));
        close.setMinHeight(page.dp(48));
        page.action(close,null,this::close);
        head.addView(close,AUTO,AUTO);
        root.addView(head,FULL,AUTO);
        if(!wide) root.addView(bar,FULL,AUTO);

        summary=page.label("",13,SUB,false);
        summary.setPadding(0,page.dp(9),0,page.dp(9));
        root.addView(summary,FULL,AUTO);
        progress=new ProgressBar(page,null,android.R.attr.progressBarStyleHorizontal);
        progress.setProgressTintList(ColorStateList.valueOf(GREEN));
        progress.setProgressBackgroundTintList(ColorStateList.valueOf(LINE));
        root.addView(progress,FULL,page.dp(4));
        empty=page.label("",15,SUB,false);
        empty.setGravity(Gravity.CENTER);
        page.add(root,empty,FULL,0,1);
        list=new ListView(page);
        list.setDivider(null);
        list.setDrawSelectorOnTop(true);
        list.setEmptyView(empty);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent,row,index,id)->{
            if(!closed && index>=0 && index<scan.hits.size() && index<rows.size()
                    && rows.get(index)==scan.hits.get(index)) actions.choose(index);
        });
        page.add(root,list,FULL,0,1);
        dialog.setContentView(root);
    }

    String input() { return field.getText().toString(); }
    void input(String value) {
        field.setText(value);
        field.setSelection(field.length());
    }

    void show() {
        if(closed || page.isDestroyed() || page.isFinishing()) return;
        if(!scan.running) field.requestFocus();
        dialog.show();
        render();
        if(selected>=0 && selected<rows.size()) list.setSelectionFromTop(selected,0);
    }

    private void fit() {
        int height=scan.query.isEmpty()?228:scan.running?674:
                Math.min(674,250+130*Math.min(4,scan.hits.size()));
        if(height==panelHeight) return;
        panelHeight=height;
        View host=page.getWindow().getDecorView();
        var screen=page.getResources().getDisplayMetrics();
        int w=host.getWidth()>0?host.getWidth():screen.widthPixels;
        int h=host.getHeight()>0?host.getHeight():screen.heightPixels;
        float scale=Math.max(1,page.getResources().getConfiguration().fontScale);
        dialog.getWindow().setLayout(Math.max(1,Math.min(w-page.dp(24),page.dp(580))),
                Math.max(1,Math.min(h-page.dp(72),page.dp(height*scale))));
    }

    void dismiss() {
        closed=true;
        list.removeCallbacks(update);
        dialog.dismiss();
    }
    private void close() {
        if(closed) return;
        dismiss();
        actions.close();
    }

    private boolean resumable() {
        return !scan.done && !scan.query.isEmpty() && input().trim().equals(scan.query);
    }
    private void updateButton() {
        String label=scan.running?"停止":resumable()?"继续":"查找";
        if(!label.contentEquals(button.getText())) button.setText(label);
    }
    private void submit() {
        if(closed) return;
        if(scan.running) { actions.stop(); return; }
        String query=input().trim();
        if(query.isEmpty()) { field.setError("输入要查找的内容"); return; }
        page.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(field.getWindowToken(),0);
        if(resumable()) actions.resume();
        else {
            selected=-1;
            actions.start(query);
        }
    }

    void refresh() {
        if(closed || !dialog.isShowing()) return;
        if(!scan.running || !busy || rows.isEmpty() && !scan.hits.isEmpty()) {
            list.removeCallbacks(update);
            render();
        } else if(!pending) {
            pending=true;
            list.postDelayed(update,100);
        }
    }

    private void render() {
        pending=false;
        if(closed) return;
        busy=scan.running;
        field.setEnabled(!busy);
        updateButton();
        boolean initial=scan.query.isEmpty();
        fit();
        String status=initial?(scan.online?"仅查找本机已缓存正文，不会下载章节":"查找本书的正文内容"):
                "找到 "+scan.total+" 处 · 已查 "+scan.scanned+" / "+scan.chapters+" 章";
        if(!initial && !busy && !scan.done && scan.error.isEmpty()) status+=" · 已暂停";
        if(scan.missing>0) status+=" · 未缓存 "+scan.missing+" 章";
        if(scan.skipped>0) status+=" · 跳过 "+scan.skipped+" 章";
        if(scan.total>scan.hits.size()) status+=" · 仅列出前 "+scan.hits.size()+" 处";
        if(!scan.error.isEmpty()) status+="\n"+scan.error;
        summary.setText(status);
        summary.setTextColor(scan.error.isEmpty()?SUB:0xffa34918);
        progress.setVisibility(initial?View.GONE:View.VISIBLE);
        progress.setMax(Math.max(1,scan.chapters));
        progress.setProgress(scan.scanned);
        empty.setText(!scan.error.isEmpty()?"可继续查找或更换关键词":initial?"输入关键词，查看所在章节和摘录":
                busy?"正在查找…":!scan.done?"已暂停查找":scan.missing>0?"已缓存正文中未找到匹配内容":"未找到匹配内容");

        boolean reset=rows.size()>scan.hits.size() || !rows.isEmpty() && rows.get(0)!=scan.hits.get(0);
        if(reset) rows.clear();
        if(reset || rows.size()!=scan.hits.size()) {
            rows.addAll(scan.hits.subList(rows.size(),scan.hits.size()));
            adapter.notifyDataSetChanged();
            if(reset) list.setSelection(0);
        }
    }

    private final class Results extends BaseAdapter {
        @Override public int getCount() { return rows.size(); }
        @Override public ReaderFind.Hit getItem(int index) { return rows.get(index); }
        @Override public long getItemId(int index) { return index; }
        @Override public View getView(int index,View recycled,ViewGroup parent) {
            LinearLayout row=(LinearLayout)recycled;
            if(row==null) {
                row=page.column();
                row.setPadding(page.dp(10),0,page.dp(10),0);
                TextView title=page.line("",14,GREEN,true);
                title.setPadding(0,page.dp(12),0,page.dp(5));
                row.addView(title,FULL,AUTO);
                TextView text=page.label("",15,INK,false);
                text.setLineSpacing(page.dp(3),1);
                text.setPadding(0,0,0,page.dp(12));
                row.addView(text,FULL,AUTO);
                page.rule(row);
            }
            ReaderFind.Hit hit=getItem(index);
            boolean current=index==selected;
            row.setBackgroundColor(current?SOFT:PAPER);
            String name=hit.chapter()>=0 && hit.chapter()<titles.size()?titles.get(hit.chapter()):"";
            if(name==null || name.isEmpty()) name="第 "+(hit.chapter()+1)+" 章";
            ((TextView)row.getChildAt(0)).setText((current?"当前 · ":"")+name);
            SpannableString excerpt=new SpannableString(hit.excerpt());
            if(hit.from()>=0 && hit.from()<hit.to() && hit.to()<=excerpt.length()) {
                excerpt.setSpan(new BackgroundColorSpan(0xffffdfa0),hit.from(),hit.to(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                excerpt.setSpan(new StyleSpan(Typeface.BOLD),hit.from(),hit.to(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            ((TextView)row.getChildAt(1)).setText(excerpt);
            return row;
        }
    }
}
