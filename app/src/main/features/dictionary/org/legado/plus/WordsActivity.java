// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.legado.plus.Words.Card;
import org.legado.plus.Words.Dict;

public final class WordsActivity extends Page {
    private static final int PICK=1, PAGE=24;
    private static final String[] FILTER={"全部","待复习","已掌握"};
    private record Prompt(String title,String message,String ok,Runnable accept) {}
    private interface Work { Runnable load() throws IOException; }
    private interface Change { String apply() throws IOException; }

    // Only the active screen observes this session. Never capture a view in a job
    // or a confirmation. Picker grants and vocabulary stay out of saved bundles.
    private static final class Session {
        final Words words;
        final ExecutorService io=Executors.newSingleThreadExecutor();
        final Handler main=new Handler(Looper.getMainLooper());
        final Runnable delayed=()->loadPage(0);
        Words.Catalog catalog;
        Words.Batch page;
        WordPanel.State lookup;
        Card card;
        Prompt prompt;
        Runnable repaint;
        Future<?> reading;
        String term="",query="",busy="",notice="";
        int filter,offset,index,scroll,listScroll,version;
        boolean notebook,review,revealed,error,writing,picking,closed;
        Session(Context app) { words=new Words(app); }

        void draw() { if(repaint!=null) repaint.run(); }

        void stopReading() {
            main.removeCallbacks(delayed);
            if(reading!=null) { reading.cancel(true); reading=null; }
            version++;
        }

        void work(String status,boolean write,Work task) {
            if(closed || writing) return;
            stopReading();
            int token=version;
            busy=status;
            writing=write;
            notice="";
            error=false;
            draw();
            Future<?> job=io.submit(()->{
                try { deliver(token,task.load()); }
                catch(IOException | RuntimeException failure) {
                    String reason=failure instanceof IOException && !TextUtils.isEmpty(failure.getMessage())
                            ?failure.getMessage():"操作失败，请重试";
                    deliver(token,()->{ error=true; notice=reason; scroll=0; });
                }
            });
            if(!write) reading=job;
        }

        void deliver(int token,Runnable update) {
            main.post(()->{
                if(closed || token!=version) return;
                writing=false;
                busy="";
                reading=null;
                update.run();
                draw();
            });
        }

        void catalog(String status,Change change) {
            work(status,change!=null,()->{
                String result=change==null?"":change.apply();
                Words.Catalog latest=words.catalog();
                return ()->{ catalog=latest; notice=result; };
            });
        }

        void install(List<Uri> files,DictionaryImport pending,String confirmed) {
            scroll=0;
            work("正在导入词典…",true,()->{
                DictionaryImport job=pending!=null?pending:words.selection(files);
                try {
                    Words.Imported r=words.install(job,confirmed);
                    Words.Catalog latest=words.catalog();
                    return ()->{
                        catalog=latest;
                        notice="已导入 "+r.name()+" · "+r.count()+" 条"+(r.skipped()>0?" · 跳过 "+r.skipped()+" 条":"");
                    };
                } catch(Words.Exists exists) {
                    return ()->prompt=new Prompt("覆盖词典？",exists.getMessage(),"确认覆盖",()->install(files,job,exists.id));
                }
            });
        }

        void manage(Dict d,String op) {
            if(writing) return;
            Runnable change=()->{
                if(!op.equals("enable")) scroll=0;
                catalog("正在更新词典…",()->{
                    words.manage(d.id(),op);
                    return op.equals("remove")?"已移除 "+d.name():"";
                });
            };
            if(op.equals("remove")) {
                prompt=new Prompt("移除词典？","将从本机移除「"+d.name()+"」，已收录的生词会保留。","确认移除",change);
                draw();
            } else change.run();
        }

        void search(String text) {
            if(writing) return;
            stopReading();
            query=text;
            scroll=0;
            page=null;
            busy="正在查找…";
            notice="";
            main.postDelayed(delayed,200);
            draw();
        }

        void loadPage(int start) {
            if(closed || writing) return;
            String key=query.trim();
            int group=filter;
            page=null;
            work("正在读取生词本…",false,()->{
                Words.Batch batch=words.list(key,group,start,PAGE);
                int at=batch.total()==0?0:Math.min(start,(batch.total()-1)/PAGE*PAGE);
                Words.Batch latest=start==at?batch:words.list(key,group,at,PAGE);
                return ()->{ page=latest; offset=at; };
            });
        }

        void changedByLookup() {
            if(closed) return;
            if(notebook && card==null) loadPage(0);
            else if(!notebook) page=null;
        }

        void leaveCard() {
            card=null;
            scroll=listScroll;
            loadPage(offset);
        }

        void master() {
            Card current=card;
            work("正在保存…",true,()->{
                Card result=words.master(current,!current.mastered());
                return ()->{ card=result; page.items().set(index,result); };
            });
        }

        void delete() {
            Card current=card;
            prompt=new Prompt("删除生词？","从生词本删除「"+current.term()+"」及其原句和查词记录。","确认删除",
                    ()->work("正在删除…",true,()->{ words.remove(current); return this::leaveCard; }));
            draw();
        }

        void close() {
            closed=true;
            stopReading();
            io.shutdown();
        }
    }

    private Session s;
    private LinearLayout content,results,footer;
    private ScrollView scroll;
    private AlertDialog confirm;
    private WordPanel lookup;
    private TextView heading;
    private int screen=-1,paint;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        s=getLastNonConfigurationInstance() instanceof Session last ? last:new Session(getApplicationContext());
        LinearLayout root=root(),bar=row();
        root.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        if(Build.VERSION.SDK_INT>=29) root.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE |
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        if(Build.VERSION.SDK_INT>=30) root.setOnApplyWindowInsetsListener((v,insets)->{
            var safe=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout()|WindowInsets.Type.ime());
            v.setPadding(safe.left,safe.top,safe.right,safe.bottom);
            return insets;
        });
        bar.setPadding(dp(6),dp(4),dp(16),dp(4));
        tool(bar,"back","返回",this::onBackPressed);
        heading=line("词典与生词本",21,INK,true);
        add(bar,heading,0,AUTO,1);
        root.addView(bar,FULL,AUTO);
        rule(root);
        scroll=new ScrollView(this);
        add(root,scroll,FULL,0,1);
        content=column();
        int inset=dp(Math.max(15,(getResources().getConfiguration().screenWidthDp-600)/2));
        content.setPadding(inset,dp(12),inset,dp(28));
        scroll.addView(content);
        footer=row();
        footer.setPadding(inset,dp(6),inset,dp(10));
        root.addView(footer,FULL,AUTO);
        if(!s.notebook && s.catalog==null && s.busy.isEmpty()) s.catalog("正在读取词典…",null);
    }

    @Override protected void onResume() {
        super.onResume();
        s.repaint=this::render;
        render();
        if(s.lookup!=null) content.post(this::showLookup);
    }

    @Override protected void onPause() {
        s.repaint=null;
        if(s.busy.isEmpty()) s.scroll=scroll.getScrollY();
        if(confirm!=null) { confirm.dismiss(); confirm=null; }
        if(lookup!=null) { lookup.close(); lookup=null; }
        super.onPause();
    }

    @Override public Object onRetainNonConfigurationInstance() { return s; }

    @Override protected void onDestroy() {
        if(!isChangingConfigurations()) s.close();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if(s.card==null) finish();
        else if(!s.writing) s.leaveCard();
    }

    private void hideKeyboard() {
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(content.getWindowToken(),0);
        content.clearFocus();
    }

    private void tab(boolean notebook) {
        if(s.notebook==notebook || s.writing) return;
        hideKeyboard();
        s.notebook=notebook;
        s.scroll=0;
        if(notebook) s.loadPage(0);
        else s.catalog("正在读取词典…",null);
    }

    private void controls(int mode) {
        screen=mode;
        content.removeAllViews();
        if(mode!=2) {
            LinearLayout tabs=row();
            option(tabs,"词典",mode==0,()->tab(false));
            option(tabs,"生词本",mode==1,()->tab(true));
            content.addView(tabs,FULL,AUTO);
            gap(content,13);
            LinearLayout search=row();
            boolean notebook=mode==1;
            EditText input=new EditText(this);
            input.setSaveEnabled(false);
            input.setSingleLine();
            input.setHint(notebook?"查找词语、释义、书名或原句":"输入要查询的词语");
            input.setTextSize(15);
            input.setTextColor(INK);
            input.setHintTextColor(SUB);
            input.setBackground(fill(WHITE,14));
            input.setMinHeight(dp(48));
            input.setPadding(dp(13),dp(10),dp(13),dp(10));
            input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(128)});
            input.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_ACTION_SEARCH);
            input.setText(notebook?s.query:s.term);
            input.setSelection(input.length());
            input.addTextChangedListener(new TextWatcher(){
                @Override public void beforeTextChanged(CharSequence t,int a,int b,int c) {}
                @Override public void onTextChanged(CharSequence t,int a,int b,int c) {}
                @Override public void afterTextChanged(Editable text) {
                    if(screen!=mode || s.repaint==null) return;
                    if(notebook) s.search(text.toString());
                    else s.term=text.toString();
                }
            });
            input.setOnEditorActionListener((v,action,event)->{
                if(notebook) { hideKeyboard(); s.loadPage(0); }
                else lookup();
                return true;
            });
            add(search,input,0,AUTO,1);
            if(!notebook) {
                gap(search,8);
                search.addView(button("查词",true,this::lookup));
            }
            content.addView(search,FULL,AUTO);
            gap(content,12);
        }
        results=column();
        content.addView(results,FULL,AUTO);
    }

    private void render() {
        if(isFinishing() || isDestroyed()) return;
        int mode=s.card!=null?2:s.notebook?1:0;
        if(mode!=screen) controls(mode);
        heading.setText(mode!=2?"词典与生词本":s.review?"翻卡复习":"生词详情");
        results.removeAllViews();
        footer.removeAllViews();
        footer.setVisibility(mode==2 && s.busy.isEmpty()?View.VISIBLE:View.GONE);
        if(mode==1) {
            LinearLayout filters=row();
            for(int i=0;i<FILTER.length;i++) {
                int which=i;
                option(filters,FILTER[i],s.filter==i,()->{
                    hideKeyboard();
                    s.filter=which;
                    s.scroll=0;
                    s.loadPage(0);
                });
            }
            results.addView(filters,FULL,AUTO);
            gap(results,12);
        }
        if(!s.busy.isEmpty()) {
            LinearLayout status=row();
            status.setPadding(0,dp(18),0,dp(18));
            status.addView(new ProgressBar(this),dp(25),dp(25));
            gap(status,10);
            add(status,label(s.busy,15,GREEN,true),0,AUTO,1);
            results.addView(status,FULL,AUTO);
        } else {
            if(!s.notice.isEmpty()) {
                TextView message=label(s.notice,14,s.error?Page.ERROR:GREEN,true);
                message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
                results.addView(message,FULL,AUTO);
                gap(results,10);
            }
            if(mode==2) detail();
            else if(mode==1) notebook();
            else dictionaries();
        }
        int token=++paint;
        scroll.post(()->{ if(token==paint && s.repaint!=null) scroll.scrollTo(0,s.scroll); });
        if(s.prompt!=null && confirm==null) {
            Prompt p=s.prompt;
            confirm=new AlertDialog.Builder(this).setTitle(p.title()).setMessage(p.message())
                    .setNegativeButton("取消",(d,i)->{ if(confirm==d) { confirm=null; s.prompt=null; } })
                    .setPositiveButton(p.ok(),(d,i)->{
                        if(s.prompt!=p || confirm!=d) return;
                        s.prompt=null;
                        confirm=null;
                        p.accept().run();
                    }).setOnCancelListener(d->{ if(confirm==d) { confirm=null; s.prompt=null; } }).show();
        }
    }

    private void option(LinearLayout parent,String name,boolean selected,Runnable click) {
        if(parent.getChildCount()>0) gap(parent,6);
        TextView choice=button(name,selected,click);
        choice.setSelected(selected);
        choice.setPadding(dp(3),dp(7),dp(3),dp(7));
        add(parent,choice,0,AUTO,1);
    }

    private LinearLayout block() {
        LinearLayout box=column();
        box.setBackground(fill(WHITE,16));
        box.setPadding(dp(15),dp(13),dp(15),dp(13));
        results.addView(box,FULL,AUTO);
        gap(results,10);
        return box;
    }

    private void lookup() {
        if(s.writing || s.lookup!=null) return;
        String term=s.term.trim();
        if(term.isEmpty()) { message("请输入要查询的词语"); return; }
        hideKeyboard();
        s.lookup=new WordPanel.State(getApplicationContext(),term,"","","");
        showLookup();
    }

    private void showLookup() {
        if(s.lookup==null || lookup!=null || s.repaint==null || isFinishing() || isDestroyed()) return;
        lookup=new WordPanel(this,s.lookup,()->{
            lookup=null;
            s.lookup=null;
            s.changedByLookup();
        });
    }

    private void pick() {
        if(s.writing || s.picking) return;
        hideKeyboard();
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true);
        try {
            s.picking=true;
            startActivityForResult(intent,PICK);
        } catch(RuntimeException unavailable) {
            s.picking=false;
            message("无法打开文件选择器");
        }
    }

    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if(request!=PICK) return;
        s.picking=false;
        if(result!=RESULT_OK || data==null) return;
        List<Uri> files=new ArrayList<>();
        Uri single=data.getData();
        if(single!=null) files.add(single);
        ClipData clip=data.getClipData();
        if(clip!=null) for(int i=0;i<clip.getItemCount() && files.size()<=4;i++) {
            Uri uri=clip.getItemAt(i).getUri();
            if(!files.contains(uri)) files.add(uri);
        }
        if(files.isEmpty() || files.size()>4 || files.stream().anyMatch(u->u==null || !"content".equals(u.getScheme()))) {
            message("请选择一份文本词典或同一套 StarDict 文件");
            return;
        }
        s.install(files,null,null);
    }

    private Switch toggle(boolean enabled,String name,Runnable onClick) {
        Switch control=new Switch(this);
        control.setChecked(enabled);
        control.setMinHeight(dp(48));
        control.setTextSize(16);
        control.setTextColor(INK);
        control.setContentDescription(name);
        control.setOnCheckedChangeListener((v,checked)->{
            s.scroll=scroll.getScrollY();
            onClick.run();
        });
        return control;
    }

    private void dictionaries() {
        if(s.catalog==null) {
            results.addView(button("重试",false,()->s.catalog("正在读取词典…",null)),FULL,AUTO);
            return;
        }
        Session data=s;
        boolean auto=!s.catalog.manual();
        LinearLayout options=block();
        Switch control=toggle(auto,"自动收录",()->data.catalog("正在保存…",()->{
            data.words.manual(auto);
            return "";
        }));
        control.setText("自动收录");
        options.addView(control,FULL,AUTO);
        options.addView(label(auto?"查到释义后自动加入生词本。":"查词时可手动加入生词本。",14,SUB,false));
        LinearLayout head=row();
        add(head,label("离线词典",18,INK,true),0,AUTO,1);
        head.addView(button("导入词典",true,this::pick));
        results.addView(head,FULL,AUTO);
        gap(results,8);
        if(!s.catalog.items().isEmpty()) {
            results.addView(label("按顺序查词，最后使用内置词典。",14,SUB,false));
            gap(results,8);
        }
        for(Dict d:s.catalog.items()) {
            LinearLayout box=block(),title=row(),links=row();
            add(title,label(d.name(),17,INK,true),0,AUTO,1);
            title.addView(toggle(d.enabled(),"启用词典 "+d.name(),()->s.manage(d,"enable")));
            box.addView(title,FULL,AUTO);
            add(links,label(d.count()+" 条",14,SUB,false),0,AUTO,1);
            if(s.catalog.items().get(0)!=d) {
                links.addView(button("优先",false,()->s.manage(d,"prefer")));
                gap(links,6);
            }
            TextView remove=button("移除",false,()->s.manage(d,"remove"));
            remove.setTextColor(Page.ERROR);
            links.addView(remove);
            box.addView(links,FULL,AUTO);
        }
        LinearLayout builtin=block();
        builtin.addView(label("内置词典",16,INK,true));
        gap(builtin,6);
        builtin.addView(label("CC-CEDICT · MDBG / CC BY-SA 4.0",14,SUB,false));
        gap(results,4);
        results.addView(label("每次选择一套词典",15,INK,true));
        gap(results,6);
        TextView help=label("文本词典请使用 UTF-8 编码，支持 .txt、.tsv、.tab、.u8。每行词语与释义用制表符隔开，也支持 CC-CEDICT 格式。\nStarDict 请同时选择同名的 .ifo、.idx 或 .idx.gz、.dict 或 .dict.dz，也可附上 .syn。\n词典和生词本仅保存在本机。",14,SUB,false);
        help.setLineSpacing(dp(3),1);
        results.addView(help);
    }

    private void notebook() {
        if(s.page==null) {
            results.addView(button("重试",false,()->s.loadPage(s.offset)),FULL,AUTO);
            return;
        }
        if(s.page.items().isEmpty()) {
            String hint=!s.query.trim().isEmpty()?"没有找到匹配的生词":switch(s.filter) {
                case 1 -> "没有待复习的生词";
                case 2 -> "还没有标记掌握的生词";
                default -> "生词本还是空的。在正文选词或在「词典」查词，即可收录。";
            };
            block().addView(label(hint,16,SUB,false));
            return;
        }
        int total=s.page.total();
        LinearLayout head=row();
        String count="共 "+total+" 个词";
        add(head,label(count,15,SUB,true),0,AUTO,1);
        head.addView(button("开始复习",true,()->open(0,true)));
        results.addView(head,FULL,AUTO);
        gap(results,10);
        for(int i=0;i<s.page.items().size();i++) {
            Card entry=s.page.items().get(i);
            int at=i;
            LinearLayout box=block(),top=row();
            add(top,line(entry.term(),19,INK,true),0,AUTO,1);
            gap(top,6);
            top.addView(line(summary(entry),13,entry.mastered()?GREEN:SUB,false));
            box.addView(top,FULL,AUTO);
            gap(box,5);
            TextView excerpt=label(entry.meaning(),15,INK,false);
            excerpt.setMaxLines(2);
            excerpt.setEllipsize(TextUtils.TruncateAt.END);
            box.addView(excerpt,FULL,AUTO);
            if(!TextUtils.isEmpty(entry.book()) || !TextUtils.isEmpty(entry.example())) {
                gap(box,6);
                box.addView(line(origin(entry),13,SUB,false),FULL,AUTO);
            }
            action(box,null,()->open(at,false));
        }
        if(total>PAGE) {
            LinearLayout pager=row();
            if(s.offset>0) pager.addView(button("上一页",false,()->page(-1)));
            TextView number=line((s.offset/PAGE+1)+" / "+((total-1)/PAGE+1),14,SUB,true);
            number.setGravity(Gravity.CENTER);
            add(pager,number,0,AUTO,1);
            if(s.offset+PAGE<total) pager.addView(button("下一页",false,()->page(1)));
            results.addView(pager,FULL,AUTO);
        }
    }

    private String summary(Card c) { return (c.mastered()?"已掌握":"待复习")+" · 查词 "+c.hits()+" 次"; }

    private String origin(Card c) {
        return (TextUtils.isEmpty(c.book())?"":"《"+c.book()+"》")+(c.example()==null?"":c.example());
    }

    private void page(int direction) {
        hideKeyboard();
        s.scroll=0;
        s.loadPage(s.offset+direction*PAGE);
    }

    private void open(int index,boolean review) {
        if(s.page==null || index>=s.page.items().size()) return;
        hideKeyboard();
        if(s.card==null) s.listScroll=scroll.getScrollY();
        s.index=index;
        s.card=s.page.items().get(index);
        s.scroll=0;
        s.notice="";
        s.review=review;
        s.revealed=!review;
        render();
    }

    private void detail() {
        Card c=s.card;
        LinearLayout box=block();
        var size=getResources().getConfiguration();
        boolean split=s.revealed && size.screenWidthDp>=520 && size.screenWidthDp>size.screenHeightDp;
        LinearLayout front=box;
        if(split) {
            box.setOrientation(LinearLayout.HORIZONTAL);
            front=column();
            add(box,front,0,AUTO,1);
            gap(box,16);
        }
        if(s.review) {
            front.addView(label("本页复习   "+(s.index+1)+" / "+s.page.items().size(),14,GREEN,true));
            gap(front,split?8:14);
        }
        front.addView(label(c.term(),26,INK,true));
        gap(front,6);
        front.addView(label(summary(c),14,SUB,false));
        if(!origin(c).isEmpty()) {
            gap(front,15);
            front.addView(label(origin(c),15,SUB,false));
        }
        if(!s.revealed) {
            if(s.index>0) option(footer,"上一个",false,()->open(s.index-1,true));
            option(footer,"查看释义",true,()->{ s.revealed=true; render(); });
            return;
        }
        if(split) {
            View divider=new View(this);
            divider.setBackgroundColor(LINE);
            box.addView(divider,Math.max(1,dp(.65f)),FULL);
            gap(box,16);
        } else {
            gap(box,16);
            rule(box);
            gap(box,14);
        }
        TextView meaning=label(c.meaning(),17,INK,false);
        meaning.setLineSpacing(dp(4),1);
        if(split) add(box,meaning,0,AUTO,1.25f);
        else box.addView(meaning,FULL,AUTO);
        if(s.review) option(footer,"隐藏释义",false,()->{s.revealed=false;s.scroll=0;render();});
        option(footer,c.mastered()?"重新学习":"标记掌握",!s.review,s::master);
        if(s.review) {
            boolean last=s.index+1==s.page.items().size();
            option(footer,last?"完成复习":"下一个",true,()->{
                if(last) s.leaveCard(); else open(s.index+1,true);
            });
        } else {
            gap(footer,8);
            TextView remove=button("删除",false,s::delete);
            remove.setTextColor(Page.ERROR);
            add(footer,remove,0,AUTO,1);
        }
    }
}
