// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Dialog;
import android.content.res.ColorStateList;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.LeadingMarginSpan;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import java.util.Objects;
import static org.legado.plus.Page.*;
import static org.legado.plus.ReadingStyle.PRESETS;

/** Editing is local to this panel. Saving a slot never changes the reader. */
final class ReaderThemePanel {
    interface Actions {
        void close();
        void apply(ReadingStyle style);
        void importFont();
    }

    private enum Step { MAIN, FONT, SLOTS, OVERWRITE, DELETE }
    record State(ReadingStyle draft,int theme,Step step,int slot,ReadingStyle expected,
                 int position,int subPosition) {}
    private final Page page;
    private final Actions actions;
    private final ReadingStyle[] slots=new ReadingStyle[3];
    private final TextView[] choices=new TextView[PRESETS.length+slots.length];
    private final boolean wide,narrow,webSourceHan;
    private Dialog dialog;
    private ScrollView settings;
    private TextView summary,font,first,second;
    private LinearLayout sample,fontList;
    private Slider size,weight,line,paragraph,margin,top,bottom;
    private Switch indent,skipBlank;
    private ReadingStyle draft,expected;
    private Step step=Step.MAIN;
    private int theme=-1,slot,position,subPosition;
    private boolean binding;

    ReaderThemePanel(Page page,Actions actions) {
        this.page=page;
        this.actions=actions;
        webSourceHan=page instanceof BookActivity reader && reader.usesWebSourceHan();
        var c=page.getResources().getConfiguration();
        wide=c.screenWidthDp>=530 && c.screenWidthDp>c.screenHeightDp;
        int width=wide?(int)(Math.min(820,c.screenWidthDp-24)*.58f)-42:Math.min(550,c.screenWidthDp-24)-32;
        narrow=width<305*Math.max(1,c.fontScale);
    }

    void show(State saved) {
        for(int i=0;i<slots.length;i++) slots[i]=ReadingStyle.slot(page,i);
        if(saved!=null) {
            draft=saved.draft;
            theme=saved.theme;
            step=saved.step;
            slot=saved.slot;
            expected=saved.expected;
            position=saved.position;
            subPosition=saved.subPosition;
            if(confirming() && !Objects.equals(expected,slots[slot])) step=Step.SLOTS;
        } else draft=ReadingStyle.load(page);
        render();
    }

    State state() {
        remember();
        return new State(draft,theme,step,slot,expected,position,subPosition);
    }

    void dismiss() {
        Dialog old=dialog;
        dialog=null;
        settings=null;
        if(old!=null) old.dismiss();
    }

    private boolean confirming() { return step==Step.OVERWRITE || step==Step.DELETE; }

    private void remember() {
        if(settings==null) return;
        if(step==Step.MAIN) position=settings.getScrollY();
        if(step==Step.SLOTS || step==Step.FONT) subPosition=settings.getScrollY();
    }

    private void go(Step next) {
        remember();
        if(step==Step.MAIN) subPosition=0;
        step=next;
        render();
    }

    private void back() {
        if(step==Step.MAIN) actions.close();
        else go(confirming()?Step.SLOTS:Step.MAIN);
    }

    private Runnable live(Runnable action) {
        Dialog owner=dialog;
        return ()->{ if(owner==dialog && owner.isShowing()) action.run(); };
    }

    private void render() {
        dismiss();
        if(page.isFinishing() || page.isDestroyed()) return;
        Dialog d=dialog=new Dialog(page,Page.dialogTheme);
        d.setCanceledOnTouchOutside(false);
        d.setOnCancelListener(v->{ if(dialog==d) back(); });
        d.getWindow().setBackgroundDrawable(page.fill(PAPER,22));
        LinearLayout root=page.column();
        int pad=page.dp(wide?13:16);
        root.setPadding(pad,page.dp(5),pad,page.dp(wide?10:14));
        d.setContentView(root);
        View host=page.getWindow().getDecorView();
        var metrics=page.getResources().getDisplayMetrics();
        int w=host.getWidth()>0?host.getWidth():metrics.widthPixels;
        int h=host.getHeight()>0?host.getHeight():metrics.heightPixels;
        boolean editing=step==Step.MAIN || step==Step.FONT;
        int width=Math.max(1,Math.min(w-page.dp(24),page.dp(editing?wide?820:550:460)));
        int height=Math.max(1,Math.min(h-page.dp(70),page.dp(748)));
        String title=switch(step) {
            case MAIN -> "阅读主题";
            case FONT -> "正文字体";
            case SLOTS -> "自定义主题";
            case OVERWRITE -> "覆盖主题";
            case DELETE -> "删除主题";
        };
        LinearLayout head=page.row();
        page.add(head,page.line(title,19,INK,true),0,AUTO,1);
        head.setMinimumHeight(page.dp(48));
        root.addView(head,FULL,AUTO);
        if(editing) {
            head.addView(step==Step.FONT?link("返回排版",GREEN,this::back):
                    link("保存与管理",GREEN,()->go(Step.SLOTS)));
            if(wide) {
                head.addView(link("取消",SUB,actions::close));
                head.addView(page.button("应用",true,live(()->actions.apply(draft))));
                page.gap(root,6);
            }
            controls(root,height);
            if(!wide) {
                page.gap(root,9);
                footer(root,"应用",()->actions.apply(draft));
            }
        } else {
            if(!confirming()) head.addView(link("返回",GREEN,this::back));
            settings=new ScrollView(page);
            LinearLayout body=page.column();
            settings.addView(body,FULL,AUTO);
            page.add(root,settings,FULL,AUTO,1);
            if(step==Step.SLOTS) manage(body);
            else confirm(root,body);
        }
        ReaderDisplay.show(d);
        d.getWindow().setLayout(width,editing?height:AUTO);
        int y=step==Step.MAIN?position:confirming()?0:subPosition;
        ScrollView view=settings;
        if(y>0) view.post(()->view.scrollTo(0,y));
    }

    private TextView link(String label,int color,Runnable action) {
        TextView v=page.label(label,15,color,true);
        v.setGravity(Gravity.CENTER);
        v.setMinHeight(page.dp(48));
        v.setMinWidth(page.dp(50));
        v.setPadding(page.dp(7),0,page.dp(7),0);
        page.action(v,null,live(action));
        return v;
    }

    private void footer(LinearLayout root,String title,Runnable fn) {
        LinearLayout bar=page.row();
        page.add(bar,page.button("取消",false,live(confirming()?this::back:actions::close)),0,AUTO,1);
        page.gap(bar,10);
        TextView primary=page.button(title,true,live(fn));
        if(step==Step.DELETE) primary.setBackground(page.fill(Page.ERROR,15));
        page.add(bar,primary,0,AUTO,1.45f);
        root.addView(bar,FULL,AUTO);
    }

    private void controls(LinearLayout root,int height) {
        LinearLayout content=wide?page.row():page.column(),preview=page.column(),body=page.column();
        page.add(root,content,FULL,0,1);
        if(wide) page.add(content,preview,0,FULL, .42f);
        else content.addView(preview,FULL,Math.max(page.dp(86),Math.min(page.dp(182),height/4)));
        content.addView(new android.widget.Space(page),page.dp(14),page.dp(10));
        settings=new ScrollView(page);
        settings.setVerticalScrollBarEnabled(true);
        settings.addView(body,FULL,AUTO);
        page.add(content,settings,wide?0:FULL,wide?FULL:0,wide ? .58f : 1);

        var card=page.fill(PAPER,15);
        card.setStroke(Math.max(1,page.dp(.7f)),LINE);
        preview.setBackground(card);
        summary=page.line("",13,GREEN,true);
        summary.setGravity(Gravity.CENTER);
        summary.setPadding(page.dp(8),page.dp(5),page.dp(8),page.dp(5));
        preview.addView(summary,FULL,AUTO);
        page.rule(preview);
        ScrollView paper=new ScrollView(page);
        paper.setContentDescription("排版预览");
        sample=page.column();
        first=page.label("",18,INK,false);
        second=page.label("",18,INK,false);
        sample.addView(first,FULL,AUTO);
        sample.addView(second,FULL,AUTO);
        sample.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            if(v==sample && r-l!=or-ol) preview();
        });
        paper.addView(sample,FULL,AUTO);
        page.add(preview,paper,FULL,0,1);
        if(step==Step.FONT) {
            fonts(body);
            return;
        }

        themeRow(body,false);
        themeRow(body,true);
        LinearLayout fonts=page.row();
        fonts.setMinimumHeight(page.dp(50));
        page.add(fonts,page.label(webSourceHan?"默认字体":"正文字体",15,INK,false),0,AUTO,1);
        font=page.line("",15,GREEN,true);
        font.setMaxWidth(page.dp(narrow?108:164));
        fonts.addView(font,AUTO,AUTO);
        fonts.addView(new Glyph(page,"next",GREEN,16),page.dp(24),page.dp(42));
        page.action(fonts,null,live(()->go(Step.FONT)));
        body.addView(fonts,FULL,AUTO);
        if(webSourceHan) {
            body.addView(page.label("本章使用思源黑体，默认字体用于普通正文",13,SUB,false),FULL,AUTO);
            page.gap(body,8);
        }
        size=new Slider(body,"字号",12,42);
        weight=new Slider(body,"加粗",0,6);
        line=new Slider(body,"行间距",0,24);
        paragraph=new Slider(body,"段间距",0,36);
        margin=new Slider(body,"侧边距",4,52);
        top=new Slider(body,"上边距",0,60);
        bottom=new Slider(body,"下边距",0,60);
        page.rule(body);
        indent=toggle("首行缩进");
        skipBlank=toggle("去除空行");
        if(narrow) {
            body.addView(indent,FULL,AUTO);
            page.rule(body);
            body.addView(skipBlank,FULL,AUTO);
        } else {
            LinearLayout toggles=page.row();
            page.add(toggles,indent,0,AUTO,1);
            page.gap(toggles,10);
            View divider=new View(page);
            divider.setBackgroundColor(LINE);
            toggles.addView(divider,Math.max(1,page.dp(.7f)),page.dp(26));
            page.gap(toggles,10);
            page.add(toggles,skipBlank,0,AUTO,1);
            body.addView(toggles,FULL,AUTO);
        }
        bind();
    }

    private String name(int i) {
        return i<PRESETS.length?PRESETS[i]:"自定义 "+(i-PRESETS.length+1);
    }

    private ReadingStyle style(int i) {
        return i<PRESETS.length?ReadingStyle.preset(i,draft.font()):slots[i-PRESETS.length];
    }

    private void themeRow(LinearLayout body,boolean custom) {
        LinearLayout row=page.row();
        for(int i=0;i<choices.length;i++) {
            if((i>=PRESETS.length)!=custom) continue;
            if(style(i)==null) { choices[i]=null; continue; }
            if(row.getChildCount()>0) page.gap(row,6);
            int index=i;
            TextView choice=choices[i]=page.label(name(i),14,GREEN,true);
            choice.setGravity(Gravity.CENTER);
            choice.setMinimumHeight(page.dp(44));
            page.action(choice,null,live(()->{
                theme=index;
                draft=style(index);
                bind();
            }));
            page.add(row,choice,0,AUTO,1);
        }
        if(row.getChildCount()>0) {
            if(custom) page.gap(body,6);
            body.addView(row,FULL,AUTO);
        }
    }

    private Switch toggle(String label) {
        Switch box=new Switch(page);
        box.setText(label);
        box.setTextColor(INK);
        box.setTextSize(15);
        box.setSwitchPadding(page.dp(6));
        box.setMinimumHeight(page.dp(50));
        int[][] states={{android.R.attr.state_checked},{}};
        box.setThumbTintList(new ColorStateList(states,new int[]{GREEN,SUB}));
        box.setTrackTintList(new ColorStateList(states,new int[]{AppAppearance.mix(Page.SOFT,Page.GREEN,.4f),LINE}));
        box.setOnCheckedChangeListener((v,checked)->changed());
        return box;
    }

    private final class Slider {
        final SeekBar bar=new SeekBar(page);
        final TextView number,less,more;
        Slider(LinearLayout body,String label,int min,int max) {
            page.rule(body);
            LinearLayout row=page.row();
            TextView key=page.label(label,14,INK,false);
            key.setMinEms(4);
            row.addView(key,AUTO,AUTO);
            number=page.label("",14,GREEN,true);
            number.setGravity(Gravity.CENTER);
            number.setMinEms(2);
            number.setContentDescription(label+"数值");
            row.addView(number,AUTO,AUTO);
            less=link("−",GREEN,()->bar.setProgress(value()-1));
            more=link("＋",GREEN,()->bar.setProgress(value()+1));
            less.setContentDescription("减小"+label);
            more.setContentDescription("增大"+label);
            for(TextView arrow:new TextView[]{less,more}) {
                arrow.setMinWidth(page.dp(44));
                arrow.setTextSize(20);
                arrow.setPadding(0,0,0,0);
            }
            bar.setContentDescription(label+"滑杆");
            bar.setMin(min);
            bar.setMax(max);
            bar.setThumbTintList(ColorStateList.valueOf(GREEN));
            bar.setProgressTintList(ColorStateList.valueOf(GREEN));
            bar.setProgressBackgroundTintList(ColorStateList.valueOf(LINE));
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
                @Override public void onProgressChanged(SeekBar b,int progress,boolean user) { changed(); }
                @Override public void onStartTrackingTouch(SeekBar b) {}
                @Override public void onStopTrackingTouch(SeekBar b) {}
            });
            if(narrow && page.getResources().getConfiguration().fontScale>1.2f) {
                body.addView(row,FULL,AUTO);
                row=page.row();
            }
            row.addView(less,AUTO,AUTO);
            page.add(row,bar,0,page.dp(48),1);
            row.addView(more,AUTO,AUTO);
            body.addView(row,FULL,AUTO);
        }
        int value() { return bar.getProgress(); }
        void show(int value) {
            if(value()!=value) bar.setProgress(value);
            number.setText(String.valueOf(value));
            less.setEnabled(value>bar.getMin());
            more.setEnabled(value<bar.getMax());
            less.setAlpha(less.isEnabled()?1f:.3f);
            more.setAlpha(more.isEnabled()?1f:.3f);
        }
    }

    private void changed() {
        if(binding || dialog==null || step!=Step.MAIN) return;
        ReadingStyle next=new ReadingStyle(draft.font(),size.value(),weight.value(),line.value(),
                paragraph.value(),margin.value(),top.value(),bottom.value(),indent.isChecked(),skipBlank.isChecked());
        if(next.equals(draft)) return;
        boolean alignBottom=next.bottom()!=draft.bottom();
        draft=next;
        bind();
        ScrollView paper=(ScrollView)sample.getParent();
        if(alignBottom) {
            paper.post(()->{ if(paper==sample.getParent()) paper.scrollTo(0,sample.getHeight()); });
        }
    }

    private int match() {
        if(theme>=0 && draft.equals(style(theme))) return theme;
        for(int i=0;i<choices.length;i++) if(draft.equals(style(i))) return i;
        return -1;
    }

    private void bind() {
        binding=true;
        theme=match();
        for(int i=0;i<choices.length;i++) {
            TextView choice=choices[i];
            if(choice==null) continue;
            boolean active=i==theme;
            if(choice.getBackground()!=null && choice.isSelected()==active) continue;
            choice.setSelected(active);
            choice.setTextColor(active?WHITE:GREEN);
            choice.setBackground(page.fill(active?GREEN:SOFT,13));
        }
        font.setText(LocalFonts.name(page,draft.font()));
        ((ScrollView)sample.getParent()).scrollTo(0,0);
        size.show(draft.size());
        weight.show(draft.weight());
        line.show(draft.line());
        paragraph.show(draft.paragraph());
        margin.show(draft.margin());
        top.show(draft.top());
        bottom.show(draft.bottom());
        indent.setChecked(draft.indent());
        skipBlank.setChecked(draft.skipBlank());
        binding=false;
        refreshSample();
    }

    private void refreshSample() {
        String label=webSourceHan && step!=Step.FONT?"本章  ·  思源黑体":
                (theme<0?"自选排版":name(theme))+"  ·  "+LocalFonts.name(page,draft.font());
        summary.setText(label+"  ·  "+draft.size()+" 号");
        preview();
    }

    private void preview() {
        int w=sample.getWidth();
        int x=w>0?draft.inset(page,w):page.dp(draft.margin());
        sample.setPadding(x,page.dp(draft.top()),x,page.dp(draft.bottom()));
        first.setPadding(0,0,0,page.dp(draft.paragraph()));
        paragraph(first,"云散了，月光洒向湖面。"+(draft.skipBlank()?"":"\n"));
        paragraph(second,"山脚下亮起一盏灯。");
    }

    private void paragraph(TextView text,String value) {
        draft.applyTo(text);
        if(webSourceHan && step!=Step.FONT) text.setTypeface(draft.weighted(LocalFonts.face(page,ReadingStyle.SOURCE_HAN)));
        SpannableString line=new SpannableString(value);
        if(draft.indent()) {
            int indent=Math.round(2*text.getTextSize());
            int available=sample.getWidth()-sample.getPaddingLeft()-sample.getPaddingRight();
            if(available>0) indent=Math.min(indent,available/2);
            line.setSpan(new LeadingMarginSpan.Standard(indent,0),0,line.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        text.setText(line);
    }

    void importedFont(int index) {
        boolean supplement=LocalFonts.isSupplement(LocalFonts.name(page,index));
        if(step!=Step.FONT) {
            if(!supplement) page.message("字体已导入，可在正文字体中选择");
            return;
        }
        if(fontList.findViewWithTag(index)==null) addFont(index);
        if(!supplement) chooseFont(index);
        View row=fontList.findViewWithTag(index);
        row.post(()->row.requestRectangleOnScreen(new android.graphics.Rect(0,0,row.getWidth(),row.getHeight()),true));
    }

    private void chooseFont(int index) {
        if(index==draft.font()) return;
        View previous=fontList.findViewWithTag(draft.font());
        if(previous!=null) selectRow(previous,false);
        draft=new ReadingStyle(index,draft.size(),draft.weight(),draft.line(),draft.paragraph(),
                draft.margin(),draft.top(),draft.bottom(),draft.indent(),draft.skipBlank());
        selectRow(fontList.findViewWithTag(index),true);
        theme=match();
        refreshSample();
    }

    private void selectRow(View row,boolean checked) {
        row.setSelected(checked);
        row.setBackground(checked?page.fill(SOFT,12):null);
    }

    private void fonts(LinearLayout body) {
        LinearLayout tools=page.row();
        page.add(tools,page.label(webSourceHan?"为普通正文选择字体":"TTF、OTF、TTC · 最大 64 MiB",13,SUB,false),0,AUTO,1);
        tools.addView(link("导入字体",GREEN,actions::importFont));
        body.addView(tools,FULL,AUTO);
        fontList=page.column();
        body.addView(fontList,FULL,AUTO);
        for(int i:LocalFonts.ids(page)) addFont(i);
        theme=match();
        refreshSample();
    }

    private void addFont(int id) {
        String name=LocalFonts.name(page,id);
        LinearLayout row=page.row();
        row.setTag(id);
        row.setPadding(page.dp(10),page.dp(8),page.dp(10),page.dp(8));
        row.setMinimumHeight(page.dp(54));
        page.add(row,page.line(name,16,INK,false),0,AUTO,1);
        // Put imports just after the bundled faces and system default. New
        // imports should be visible even after reopening a short phone panel.
        if(id>=ReadingStyle.FONTS.length) {
            View generic=fontList.findViewWithTag(1);
            fontList.addView(row,generic==null?-1:fontList.indexOfChild(generic),new LinearLayout.LayoutParams(FULL,AUTO));
        } else fontList.addView(row,FULL,AUTO);
        if(LocalFonts.isSupplement(name)) {
            row.addView(page.line("竖排补字",14,SUB,false),AUTO,AUTO);
            return;
        }
        TextView example=page.line(narrow?"山水 Aa":"山水 Aa 123",18,GREEN,false);
        example.setTypeface(ReadingStyle.preset(0,id).face(page));
        row.addView(example,AUTO,AUTO);
        selectRow(row,id==draft.font());
        page.action(row,name,live(()->chooseFont(id)));
    }

    private String describe(ReadingStyle style) {
        return LocalFonts.name(page,style.font())+" · "+style.size()+" 号 · 行间距 "+style.line()+" · 段间距 "+style.paragraph();
    }

    private void manage(LinearLayout body) {
        body.addView(page.label("保存当前预览，点「应用」才会更改正文。",14,SUB,false),FULL,AUTO);
        page.gap(body,12);
        for(int i=0;i<slots.length;i++) {
            int index=i;
            String title=name(i+PRESETS.length);
            ReadingStyle value=slots[i];
            LinearLayout row=page.row();
            row.setMinimumHeight(page.dp(56));
            TextView label=page.label(title,16,INK,true);
            label.setMinimumHeight(page.dp(48));
            page.add(row,label,0,AUTO,1);
            if(value==null) {
                TextView save=link("保存",GREEN,()->save(index,null,draft));
                save.setContentDescription("保存"+title);
                row.addView(save,AUTO,AUTO);
            } else {
                page.action(label,"预览"+title,live(()->{
                    theme=PRESETS.length+index;
                    draft=value;
                    go(Step.MAIN);
                }));
                TextView overwrite=link("覆盖",GREEN,()->ask(index,Step.OVERWRITE));
                TextView delete=link("删除",Page.ERROR,()->ask(index,Step.DELETE));
                overwrite.setContentDescription("覆盖"+title);
                delete.setContentDescription("删除"+title);
                row.addView(overwrite,AUTO,AUTO);
                row.addView(delete,AUTO,AUTO);
            }
            body.addView(row,FULL,AUTO);
            if(value!=null) {
                body.addView(page.label(describe(value),14,SUB,false),FULL,AUTO);
                page.gap(body,14);
            }
            if(i<slots.length-1) page.rule(body);
        }
    }

    private void ask(int index,Step action) {
        slot=index;
        expected=slots[index];
        go(action);
    }

    private void confirm(LinearLayout root,LinearLayout body) {
        boolean remove=step==Step.DELETE;
        String title=name(slot+PRESETS.length);
        String prompt=remove?"删除「"+title+"」？":"用当前预览覆盖「"+title+"」？";
        body.addView(page.label(prompt,17,INK,true),FULL,AUTO);
        page.gap(body,9);
        body.addView(page.label("原设置  "+describe(expected),14,SUB,false),FULL,AUTO);
        page.gap(body,9);
        body.addView(page.label(remove?"正文排版保持不变。":"新设置  "+describe(draft),14,GREEN,false),FULL,AUTO);
        page.gap(root,15);
        footer(root,remove?"确认删除":"确认覆盖",()->save(slot,expected,remove?null:draft));
    }

    private void save(int i,ReadingStyle previous,ReadingStyle value) {
        ReadingStyle current=ReadingStyle.slot(page,i);
        if(!Objects.equals(previous,current)) {
            slots[i]=current;
            page.message("主题已变化，请重新选择");
            go(Step.SLOTS);
            return;
        }
        if(!ReadingStyle.saveSlot(page,i,value)) {
            page.message("未能保存主题设置，请重试");
            return;
        }
        slots[i]=value;
        if(value!=null) theme=PRESETS.length+i;
        page.message((value==null?"已删除":"已保存")+name(PRESETS.length+i));
        go(Step.MAIN);
    }
}
