// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Dialog;
import android.os.Build;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import org.legado.plus.ReaderNotes.Item;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.legado.plus.Page.*;

/** A reader-owned dialog. Only State, never a View or Activity, survives rotation. */
final class ReaderNotesPanel {
    interface Actions {
        void close();
        void jump(Item item);
        boolean create(Selection range,String value);
        boolean edit(Item item,String value);
        boolean delete(Item item);
        void export(List<Item> matches,boolean markdown,String kind);
    }

    private enum Step { LIST, DETAIL, EDIT, CLEAR, DELETE, EXPORT }
    record Selection(String chapter,String document,int from,int to,String quote) {
        boolean valid(TxtPosition page) {
            return page.chapter.equals(chapter) && page.document.equals(document)
                    && page.body.startsWith(quote,from) && to==from+quote.length();
        }
    }
    record State(String kind,String query,int first,int top,String anchor,Step step,
                 String revision,int scroll,String draft,int cursor,Selection range,boolean fromText) {
        static State detail(String revision) {
            return new State("全部","",0,0,revision,Step.DETAIL,revision,0,"",0,null,true);
        }
        static State writing(TxtPosition page,int from,int to,Marks.Entry entry) {
            String note=entry==null?"":entry.note,rev=entry==null?"":entry.revision;
            Selection where=new Selection(page.chapter,page.document,from,to,page.body.substring(from,to));
            return new State("全部","",0,0,rev,Step.EDIT,rev,0,note,note.length(),where,false);
        }
    }
    private Selection range;
    private boolean fromText;
    private static final String[] KINDS={"全部","书签","划线","笔记"};
    private final BookActivity page;
    private final Actions actions;
    private final TextView[] tabs=new TextView[KINDS.length];
    private final boolean wide;
    private Dialog window;
    private ListView list;
    private ScrollView detail;
    private EditText field;
    private TextView count,export;
    private List<Item> items,matches;
    private Item selected;
    private Step step=Step.LIST;
    private String query="",kind=KINDS[0],draft="",anchor="";
    private int first,top,scroll,cursor;
    private final Runnable search=()->filter(true);

    ReaderNotesPanel(BookActivity page,Actions actions) {
        this.page=page;
        this.actions=actions;
        var c=page.getResources().getConfiguration();
        wide=c.screenHeightDp<440 && c.screenWidthDp>=490 && c.fontScale<1.45f;
    }

    void show(List<Item> items,State state) {
        this.items=items;
        if(state!=null) {
            kind=state.kind;
            query=state.query;
            first=state.first;
            top=state.top;
            anchor=state.anchor;
            for(Item item:items) if(item.entry().revision.equals(state.revision)) {
                selected=item;
                break;
            }
            if(selected!=null || state.range!=null && state.revision.isEmpty()) {
                fromText=state.fromText;
                range=state.range;
                step=state.step;
                draft=state.draft;
                cursor=state.cursor;
                scroll=state.scroll;
            }
        }
        render();
    }

    State state() {
        remember();
        // Returning from the system picker must never reopen the export prompt.
        return new State(kind,query,first,top,anchor,step==Step.EXPORT?Step.LIST:step,
                selected==null?"":selected.entry().revision,scroll,draft,cursor,range,fromText);
    }

    private void remember() {
        if(list!=null && list.getChildCount()>0) {
            first=list.getFirstVisiblePosition();
            top=list.getChildAt(0).getTop();
            anchor=first>=0 && first<matches.size()?matches.get(first).entry().revision:"";
        }
        if(detail!=null) scroll=detail.getScrollY();
        if(step==Step.EDIT && field!=null) {
            draft=field.getText().toString();
            cursor=Math.max(0,field.getSelectionEnd());
        }
    }

    boolean listing() {return window!=null && step==Step.LIST;}

    void refresh(List<Item> latest) {
        // Never discard an active draft, a deletion prompt or the export
        // selection because a sync completed in the background.
        if(!listing()) return;
        if(list==null || latest.isEmpty()) { replace(latest); return; }
        remember();
        items=latest;
        filter(false);
        ((Rows)list.getAdapter()).notifyDataSetChanged();
        restoreScroll();
    }

    void replace(List<Item> items) {
        if(window==null) return;
        if(range!=null || fromText) { actions.close(); return; }
        remember();
        this.items=items;
        selected=null;
        draft="";
        step=Step.LIST;
        render();
    }

    void dismiss() {
        Dialog old=window;
        window=null;
        if(field!=null) field.removeCallbacks(search);
        field=null;
        detail=null;
        list=null;
        if(old!=null) old.dismiss();
    }

    private void back() {
        if(step==Step.EDIT && range!=null || step==Step.DETAIL && fromText) { actions.close(); return; }
        switch(step) {
            case LIST -> { actions.close(); return; }
            case CLEAR -> step=Step.EDIT;
            case EDIT, DELETE -> step=Step.DETAIL;
            case DETAIL, EXPORT -> step=Step.LIST;
        }
        render();
    }

    private Runnable live(Runnable action) {
        Dialog owner=window;
        return ()->{ if(window==owner && owner.isShowing()) action.run(); };
    }

    private void render() {
        dismiss();
        if(page.isFinishing() || page.isDestroyed()) return;
        Dialog d=window=new Dialog(page,Page.dialogTheme);
        d.setCanceledOnTouchOutside(false);
        d.setOnCancelListener(v->{ if(window==d) back(); });
        d.getWindow().setBackgroundDrawable(page.fill(PAPER,22));
        d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE |
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        LinearLayout root=page.column();
        root.setPadding(page.dp(16),page.dp(5),page.dp(16),page.dp(12));
        root.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        if(Build.VERSION.SDK_INT>=29) root.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        d.setContentView(root);
        switch(step) {
            case LIST -> overview(root);
            case DETAIL -> details(root);
            case EDIT -> editor(root);
            case DELETE, CLEAR -> confirmation(root);
            case EXPORT -> formats(root);
        }
        ReaderDisplay.show(d);
        if(step==Step.EDIT && range!=null) {
            field.requestFocus();
            d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE |
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        }
        View host=page.getWindow().getDecorView();
        var screen=page.getResources().getDisplayMetrics();
        int w=host.getWidth()>0?host.getWidth():screen.widthPixels;
        int h=host.getHeight()>0?host.getHeight():screen.heightPixels;
        boolean full=list!=null || step==Step.DETAIL && !fromText || step==Step.EDIT;
        d.getWindow().setLayout(Math.max(1,Math.min(w-page.dp(24),page.dp(full?582:440))),
                full?Math.max(1,Math.min(h-page.dp(72),page.dp(step==Step.EDIT?428:654))):AUTO);
    }

    private LinearLayout heading(LinearLayout root,String title) {
        LinearLayout bar=page.row();
        bar.setMinimumHeight(page.dp(48));
        boolean inline=wide && (step==Step.EDIT || step==Step.LIST && !items.isEmpty());
        page.add(bar,page.line(title,wide?16:19,INK,true),inline?AUTO:0,AUTO,inline?0:1);
        root.addView(bar,FULL,AUTO);
        return bar;
    }

    private TextView link(LinearLayout bar,String label,int color,Runnable fn) {
        TextView action=page.label(label,15,color,true);
        action.setGravity(Gravity.CENTER);
        action.setMinWidth(page.dp(48));
        action.setMinHeight(page.dp(48));
        action.setPadding(page.dp(6),0,page.dp(6),0);
        page.action(action,null,live(fn));
        bar.addView(action,AUTO,AUTO);
        return action;
    }

    private EditText input(String hint,String text,boolean multiline) {
        EditText edit=new EditText(page);
        edit.setSaveEnabled(false);
        edit.setTextSize(multiline?16:15);
        edit.setTextColor(INK);
        edit.setHintTextColor(SUB);
        edit.setHint(hint);
        edit.setBackground(page.fill(SOFT,13));
        edit.setPadding(page.dp(11),page.dp(9),page.dp(11),page.dp(9));
        if(multiline) {
            edit.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            edit.setMinLines(wide?2:4);
            edit.setGravity(Gravity.TOP|Gravity.START);
        } else {
            edit.setSingleLine();
            edit.setMinHeight(page.dp(44));
        }
        edit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(multiline?257:256)});
        edit.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|EditorInfo.IME_FLAG_NO_EXTRACT_UI|
                (multiline?EditorInfo.IME_ACTION_NONE:EditorInfo.IME_ACTION_SEARCH));
        edit.setText(text);
        edit.setSelection(multiline?Math.min(cursor,edit.length()):edit.length());
        return edit;
    }

    private void watch(Runnable changed) {
        Dialog owner=window;
        field.addTextChangedListener(new TextWatcher(){
            @Override public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
            @Override public void onTextChanged(CharSequence s,int start,int before,int count) {}
            @Override public void afterTextChanged(Editable s) { if(window==owner) changed.run(); }
        });
    }

    private void overview(LinearLayout root) {
        LinearLayout head=heading(root,"阅读笔记");
        if(items.isEmpty()) {
            link(head,"关闭",GREEN,actions::close);
            LinearLayout body=body(root,false);
            body.addView(page.label("点顶部「书签」收藏当前页。长按正文选中文字，即可划线或写笔记。",15,SUB,false));
            page.gap(body,16);
            body.addView(page.button("知道了",true,live(actions::close)),FULL,AUTO);
            return;
        }
        field=input("查找章节、摘录或笔记",query,false);
        if(wide) {
            page.gap(head,10);
            page.add(head,field,0,AUTO,1);
        }
        count=page.line("",13,SUB,false);
        count.setPadding(page.dp(8),0,page.dp(6),0);
        head.addView(count,AUTO,AUTO);
        export=link(head,"导出",GREEN,()->{
            if(matches.isEmpty()) return;
            remember();
            step=Step.EXPORT;
            render();
        });
        link(head,"关闭",GREEN,actions::close);
        if(!wide) root.addView(field,FULL,AUTO);
        page.gap(root,8);
        LinearLayout filters=page.row();
        for(int i=0;i<KINDS.length;i++) {
            if(i>0) page.gap(filters,5);
            String label=KINDS[i];
            TextView t=tabs[i]=page.label(label,14,GREEN,true);
            t.setGravity(Gravity.CENTER);
            t.setMinHeight(page.dp(42));
            page.action(t,null,live(()->{
                kind=label;
                filter(true);
                hideKeyboard();
            }));
            page.add(filters,t,0,AUTO,1);
        }
        root.addView(filters,FULL,AUTO);
        TextView empty=page.label("没有符合条件的记录",15,SUB,false);
        empty.setGravity(Gravity.CENTER);
        page.add(root,empty,FULL,0,1);
        list=new ListView(page);
        list.setDivider(null);
        list.setDrawSelectorOnTop(true);
        list.setEmptyView(empty);
        page.add(root,list,FULL,0,1);
        filter(false);
        list.setAdapter(new Rows());
        restoreScroll();
        Dialog owner=window;
        list.setOnItemClickListener((parent,row,i,id)->{
            if(window!=owner || !list.isEnabled() || i>=matches.size() || row.getTag()!=matches.get(i)) return;
            remember();
            selected=matches.get(i);
            step=Step.DETAIL;
            scroll=0;
            render();
        });
        watch(()->{
            query=field.getText().toString();
            list.setEnabled(false);
            export.setEnabled(false);
            field.removeCallbacks(search);
            field.postDelayed(search,125);
        });
        field.setOnEditorActionListener((v,id,k)->{
            if(window==owner) { filter(true); hideKeyboard(); }
            return true;
        });
    }

    private void restoreScroll() {
        for(int i=0;i<matches.size();i++) if(matches.get(i).entry().revision.equals(anchor)) {first=i;break;}
        if(!matches.isEmpty()) list.setSelectionFromTop(Math.min(first,matches.size()-1),top);
    }

    private void hideKeyboard() {
        page.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(field.getWindowToken(),0);
    }

    private void filter(boolean reset) {
        if(list==null || field==null) return;
        field.removeCallbacks(search);
        matches=ReaderNotes.filter(items,kind,query);
        list.setEnabled(true);
        count.setText(matches.size()+" 条");
        export.setEnabled(!matches.isEmpty());
        export.setAlpha(matches.isEmpty()?.45f:1f);
        for(TextView tab:tabs) {
            boolean active=kind.contentEquals(tab.getText());
            tab.setSelected(active);
            tab.setTextColor(active?WHITE:GREEN);
            tab.setBackground(page.fill(active?GREEN:SOFT,12));
        }
        if(reset) {
            first=top=0;
            anchor="";
            ((Rows)list.getAdapter()).notifyDataSetChanged();
            list.setSelection(0);
        }
    }

    private final class Rows extends BaseAdapter {
        @Override public int getCount() { return matches.size(); }
        @Override public Item getItem(int i) { return matches.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i,View recycled,ViewGroup parent) {
            LinearLayout row=(LinearLayout)recycled;
            if(row==null) {
                row=page.column();
                row.setPadding(page.dp(9),0,page.dp(9),0);
                TextView header=page.line("",14,GREEN,true);
                header.setPadding(0,page.dp(13),0,page.dp(4));
                row.addView(header,FULL,AUTO);
                TextView quote=page.label("",15,INK,false);
                quote.setLineSpacing(page.dp(2),1);
                quote.setMaxLines(3);
                quote.setEllipsize(TextUtils.TruncateAt.END);
                quote.setPadding(0,0,0,page.dp(9));
                row.addView(quote,FULL,AUTO);
                TextView note=page.label("",15,GREEN,true);
                note.setMaxLines(2);
                note.setEllipsize(TextUtils.TruncateAt.END);
                note.setPadding(0,0,0,page.dp(9));
                row.addView(note,FULL,AUTO);
                page.rule(row);
            }
            Item item=getItem(i);
            row.setTag(item);
            row.setBackgroundColor(item==selected?SOFT:PAPER);
            TextView title=(TextView)row.getChildAt(0),note=(TextView)row.getChildAt(2);
            title.setText(item.kind()+" · "+(item.chapter()<0?"原章节不可用":item.title()));
            title.setTextColor(item.chapter()<0?Page.ERROR:GREEN);
            ((TextView)row.getChildAt(1)).setText(page.displayExcerpt(item.entry(),quote(item).replace('\n',' ')));
            note.setText(item.entry().note);
            note.setVisibility(item.entry().note.isEmpty()?View.GONE:View.VISIBLE);
            return row;
        }
    }

    private String quote(Item item) {
        if(!item.entry().quote.isEmpty()) return item.entry().quote;
        return item.fixed()?"第 "+(item.chapter()+1)+" 页":"无摘录";
    }

    private LinearLayout body(LinearLayout root,boolean fill) {
        ScrollView scroll=new ScrollView(page);
        LinearLayout body=page.column();
        body.setPadding(0,page.dp(8),0,page.dp(8));
        scroll.addView(body,FULL,AUTO);
        page.add(root,scroll,FULL,fill?0:AUTO,1);
        return body;
    }

    private void details(LinearLayout root) {
        LinearLayout head=heading(root,selected.kind()+"详情");
        link(head,"删除",Page.ERROR,()->{ remember();step=Step.DELETE;render(); });
        link(head,fromText?"关闭":"返回",GREEN,this::back);
        LinearLayout body=body(root,!fromText);
        detail=(ScrollView)body.getParent();
        if(scroll>0) {
            ScrollView view=detail;
            int y=scroll;
            view.post(()->view.scrollTo(0,y));
        }
        boolean valid=selected.chapter()>=0 && !fromText;
        body.addView(page.label(valid || fromText?selected.title():"原章节不可用，仍可导出",15,valid || fromText?GREEN:Page.ERROR,true));
        page.gap(body,10);
        TextView full=page.label("",16,INK,false);
        full.setText(page.displayExcerpt(selected.entry(),quote(selected)));
        full.setTextIsSelectable(true);
        full.setLineSpacing(page.dp(4),1);
        body.addView(full,FULL,AUTO);
        if(!selected.entry().note.isEmpty()) {
            page.gap(body,14);
            body.addView(page.label("我的笔记",14,GREEN,true));
            page.gap(body,6);
            TextView note=page.label(selected.entry().note,16,INK,false);
            note.setLineSpacing(page.dp(4),1);
            note.setPadding(page.dp(12),page.dp(12),page.dp(12),page.dp(12));
            note.setBackground(page.fill(SOFT,12));
            body.addView(note,FULL,AUTO);
        }
        LinearLayout bar=page.row();
        if(!selected.entry().bookmark()) {
            String label=selected.entry().note.isEmpty()?"添加笔记":"编辑笔记";
            page.add(bar,page.button(label,!valid,live(()->{
                remember();
                draft=selected.entry().note;
                cursor=draft.length();
                step=Step.EDIT;
                render();
            })),0,AUTO,1);
            if(valid) page.gap(bar,10);
        }
        if(valid) page.add(bar,page.button("跳转原文",true,live(()->actions.jump(selected))),0,AUTO,1);
        root.addView(bar,FULL,AUTO);
    }

    private void editor(LinearLayout root) {
        String original=selected==null?"":selected.entry().note;
        LinearLayout head=heading(root,selected==null?"写笔记":original.isEmpty()?"添加笔记":"编辑笔记");
        field=input("输入你的想法",draft,true);
        if(wide) {
            // A landscape IME can leave only one toolbar of usable height.
            // Keep the caret, Cancel and Save within that same row.
            field.setMaxLines(2);
            field.setPadding(page.dp(10),page.dp(4),page.dp(10),page.dp(4));
            page.gap(head,10);
            page.add(head,field,0,AUTO,1);
        }
        link(head,"取消",GREEN,this::back);
        TextView save=link(head,"保存",GREEN,()->{
            remember();
            String value=draft.trim();
            if(value.getBytes(UTF_8).length>256) {
                field.setError("笔记最多 256 字节，约 85 个汉字");
            } else if(value.isEmpty()) {
                if(original.isEmpty()) field.setError("请输入笔记内容");
                else { step=Step.CLEAR; render(); }
            } else if(value.equals(original)) back();
            else if(selected==null) {
                if(actions.create(range,value)) actions.close();
            }
            else actions.edit(selected,value);
        });
        LinearLayout body=body(root,true);
        if(!wide) body.addView(field,FULL,AUTO);
        else body.setPadding(0,0,0,page.dp(8));
        TextView size=page.label("",13,SUB,false);
        size.setGravity(Gravity.END);
        size.setPadding(0,wide?0:page.dp(5),0,page.dp(12));
        body.addView(size,FULL,AUTO);
        Runnable update=()->{
            String value=field.getText().toString().trim();
            int bytes=value.getBytes(UTF_8).length;
            size.setText(bytes+" / 256 字节");
            size.setTextColor(bytes>256?Page.ERROR:SUB);
            boolean remove=value.isEmpty() && !original.isEmpty();
            save.setText(remove?"只删笔记":"保存");
            save.setTextColor(remove?Page.ERROR:GREEN);
        };
        watch(update);
        update.run();
        body.addView(page.label(selected==null?"选中的文字":selected.title(),14,GREEN,true));
        page.gap(body,6);
        TextView preview=page.label("",15,SUB,false);
        preview.setText(page.displayExcerpt(selected==null?null:selected.entry(),selected==null?range.quote:quote(selected)));
        body.addView(preview,FULL,AUTO);
    }

    private void confirmation(LinearLayout root) {
        boolean keepLine=step==Step.CLEAR;
        String title=keepLine?"只删笔记":"删除"+selected.kind();
        String prompt=keepLine?"只删除笔记内容，保留原划线。":
                !selected.entry().note.isEmpty()?"这条笔记和对应划线将一并删除。":"确定删除这条"+selected.kind()+"吗？";
        heading(root,title);
        LinearLayout body=body(root,false);
        body.addView(page.label(prompt,15,INK,false),FULL,AUTO);
        page.gap(body,10);
        TextView preview=page.label("",14,SUB,false);
        preview.setText(selected.entry().note.isEmpty()?page.displayExcerpt(selected.entry(),quote(selected)):selected.entry().note);
        preview.setMaxLines(3);
        preview.setEllipsize(TextUtils.TruncateAt.END);
        body.addView(preview,FULL,AUTO);
        page.gap(root,8);
        LinearLayout bar=page.row();
        page.add(bar,page.button("取消",false,live(this::back)),0,AUTO,1);
        page.gap(bar,8);
        TextView yes=page.button("确认删除",true,live(()->{
            if(keepLine) actions.edit(selected,"");
            else actions.delete(selected);
        }));
        yes.setBackground(page.fill(Page.ERROR,15));
        page.add(bar,yes,0,AUTO,1);
        root.addView(bar,FULL,AUTO);
    }

    private void formats(LinearLayout root) {
        link(heading(root,"导出笔记"),"取消",GREEN,this::back);
        LinearLayout body=body(root,false);
        String scope=query.trim().isEmpty() && kind.equals(KINDS[0])?"本书全部":"当前筛选的";
        body.addView(page.label("导出"+scope+" "+matches.size()+" 条记录，含章节、摘录和笔记。",15,SUB,false));
        page.gap(body,14);
        for(String name:new String[]{"Markdown","TXT"}) {
            boolean md=name.equals("Markdown");
            if(!md) page.gap(body,9);
            body.addView(page.button(name,md,live(()->actions.export(new ArrayList<>(matches),md,kind))),FULL,AUTO);
        }
    }
}
