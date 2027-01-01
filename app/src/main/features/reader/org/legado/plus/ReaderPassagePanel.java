// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Dialog;
import android.icu.text.BreakIterator;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.graphics.Path;
import android.graphics.Region;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import static org.legado.plus.Page.*;

/** Keep the reader at its original page while adjusting the far end of a quote. */
final class ReaderPassagePanel {
    interface Commit { void save(int start,int end,boolean note); }
    private final ReaderSlice.Passage passage;
    private final CharSequence displayed;
    private final BreakIterator chars=BreakIterator.getCharacterInstance();
    private final ScrollView scroll;
    private final TextView preview,shorter,longer,count;
    private final int minimum;
    private int edge;

    static int first(ReaderSlice.Passage p) {
        String text=p.text();
        int i=p.seam();
        if(p.forward()) {
            while(i<text.length() && Character.isWhitespace(text.charAt(i))) i++;
        } else {
            while(i>0 && Character.isWhitespace(text.charAt(i-1))) i--;
        }
        BreakIterator chars=BreakIterator.getCharacterInstance();
        chars.setText(text);
        return p.forward()?chars.following(i):chars.preceding(i);
    }

    ReaderPassagePanel(BookActivity host,Dialog dialog,ReaderSlice.Passage p,int first,Commit commit) {
        passage=p;
        displayed=host.displayExcerpt(null,p.text());
        chars.setText(p.text());
        minimum=edge=first;
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout body=host.column(),head=host.row(),actions=host.row();
        Window window=dialog.getWindow();
        window.setBackgroundDrawable(host.fill(PAPER,20));
        body.setPadding(host.dp(18),host.dp(10),host.dp(18),host.dp(14));
        host.add(head,host.line("跨页选取",19,INK,true),0,AUTO,1);
        count=host.line("",14,SUB,false);
        head.addView(count);
        host.gap(head,10);
        shorter=host.button("−",false,()->step(false));
        shorter.setContentDescription("缩短选区");
        longer=host.button("＋",false,()->step(true));
        longer.setContentDescription("延长选区");
        head.addView(shorter,host.dp(48),host.dp(48));
        host.gap(head,6);
        head.addView(longer,host.dp(48),host.dp(48));
        body.addView(head);
        body.addView(host.label(p.forward()?"点击文字调整终点":"点击文字调整起点",14,SUB,false));
        host.gap(body,10);
        scroll=new ScrollView(host) {
            @Override protected void onMeasure(int width,int height) {
                int cap=Math.min(host.dp(272),MeasureSpec.getSize(height));
                super.onMeasure(width,MeasureSpec.makeMeasureSpec(cap,MeasureSpec.AT_MOST));
                // Initially show whole lines even when opening at the end.
                var layout=((TextView)getChildAt(0)).getLayout();
                if(layout==null || layout.getHeight()<=cap) return;
                int line=layout.getLineForVertical(p.forward()?cap:layout.getHeight()-cap);
                int fit=p.forward()?layout.getLineTop(line):
                        layout.getHeight()-layout.getLineTop(line+1);
                if(fit>0) setMeasuredDimension(getMeasuredWidth(),fit);
            }
        };
        preview=host.label("",18,INK,false);
        preview.setLineSpacing(host.dp(6),1);
        preview.setGravity(Gravity.TOP);
        preview.setOnTouchListener((v,e)->{
            if(e.getActionMasked()==MotionEvent.ACTION_UP) {
                int i=hit((int)e.getX(),(int)e.getY());
                if(i>=0) {
                    edge=p.forward()?Math.max(minimum,i):Math.min(minimum,i);
                    render(false);
                }
            }
            return true;
        });
        scroll.addView(preview,FULL,AUTO);
        host.add(body,scroll,FULL,AUTO,1);
        host.gap(body,10);
        host.add(actions,host.button("取消",false,dialog::dismiss),0,AUTO,1);
        for(boolean note:new boolean[]{true,false}) {
            host.gap(actions,8);
            host.add(actions,host.button(note?"写笔记":"划线",!note,()->{
                dialog.dismiss();
                commit.save(p.base()+from(),p.base()+to(),note);
            }),0,AUTO,1);
        }
        body.addView(actions);
        dialog.setContentView(body);
        ReaderDisplay.show(dialog);
        window.setLayout(Math.min(host.dp(540),host.getWindow().getDecorView().getWidth()-host.dp(28)),AUTO);
        render(true);
    }

    // Android gives the nearest caret. Check both neighboring graphemes so
    // the right half of a glyph still selects that glyph, including in RTL.
    private int hit(int x,int y) {
        var layout=preview.getLayout();
        if(layout==null || y<0 || y>=layout.getHeight()) return -1;
        int line=layout.getLineForVertical(y);
        int at=layout.getOffsetForHorizontal(line,x);
        Path path=new Path();
        Region hit=new Region(),pixel=new Region(x,y,x+1,y+1);
        int start=at>0?chars.preceding(at):0;
        for(int i=0;i<2 && start>=0 && start<passage.text().length();i++) {
            int end=chars.following(start);
            if(end<0) break;
            layout.getSelectionPath(start,end,path);
            hit.setPath(path,pixel);
            if(!hit.isEmpty()) return passage.forward()?end:start;
            start=end;
        }
        return -1;
    }

    private int from() { return passage.forward()?0:edge; }
    private int to() { return passage.forward()?edge:passage.text().length(); }
    private void step(boolean grow) {
        int i=passage.forward()==grow?chars.following(edge):chars.preceding(edge);
        if(i!=BreakIterator.DONE) { edge=i; render(true); }
    }

    private void render(boolean follow) {
        String text=passage.text();
        SpannableString ink=new SpannableString(displayed);
        int highlight=Page.night?0xff325846:0xffbce4d6;
        ink.setSpan(new BackgroundColorSpan(highlight),from(),to(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if(displayed instanceof Spanned) CompanionGlyphs.decorate(ink,from(),to(),highlight,false);
        preview.setText(ink);
        count.setText(text.codePointCount(from(),to())+" 字");
        shorter.setEnabled(edge!=minimum);
        longer.setEnabled(passage.forward()?edge<text.length():edge>0);
        shorter.setAlpha(shorter.isEnabled()?1f:.35f);
        longer.setAlpha(longer.isEnabled()?1f:.35f);
        if(follow) preview.post(()->{
            var layout=preview.getLayout();
            if(layout==null) return;
            int y=layout.getLineTop(layout.getLineForOffset(edge));
            scroll.scrollTo(0,Math.max(0,y-scroll.getHeight()/2));
        });
    }
}
