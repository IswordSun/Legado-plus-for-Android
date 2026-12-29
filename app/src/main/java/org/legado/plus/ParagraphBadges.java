// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.Layout;
import android.widget.TextView;
import java.util.ArrayList;
import org.json.JSONArray;
import org.json.JSONObject;

/** Paint in unused space after a paragraph. Never insert spans, breaks or selectable text. */
final class ParagraphBadges {
    private final ReaderViewport viewport;
    private final Paint ink=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int gap,pad,size,touch;
    private final ArrayList<Badge> badges=new ArrayList<>();
    private JSONObject summary;
    private String chapter,document;
    private ReaderSlice slice;
    private TextView prose;
    private int drawn,scrollY;

    private static final class Badge {
        final JSONObject mark;
        final String label;
        final int end;
        final RectF bounds=new RectF();
        int frame;
        Badge(JSONObject mark) {
            this.mark=mark;
            end=mark.optInt("end");
            long n=mark.optLong("count");
            label=n>99?"99+":Long.toString(n);
        }
    }

    ParagraphBadges(Page host,ReaderViewport viewport) {
        this.viewport=viewport;
        gap=host.dp(4);
        pad=host.dp(5);
        size=host.dp(18);
        touch=host.dp(20);
        ink.setTextAlign(Paint.Align.CENTER);
        ink.setTypeface(Typeface.DEFAULT_BOLD);
        ink.setTextSize(host.dp(11));
    }

    void bind(TxtPosition page,ReaderSlice slice,TextView prose) {
        if(summary!=null && (!page.chapter.equals(chapter) || !page.document.equals(document))) show(null);
        chapter=page.chapter;
        document=page.document;
        this.slice=slice;
        this.prose=prose;
        drawn++;
    }

    JSONObject summary() { return summary; }
    boolean available() { return slice!=null; }

    void show(JSONObject data) {
        summary=data;
        badges.clear();
        JSONArray marks=data==null?null:data.optJSONArray("marks");
        for(int i=0;marks!=null && i<marks.length();i++) {
            JSONObject mark=marks.optJSONObject(i);
            if(mark!=null && mark.optInt("end")>0) badges.add(new Badge(mark));
        }
        drawn++;
        viewport.invalidate();
    }

    void draw(Canvas canvas) {
        drawn++;
        if(summary==null || slice==null || prose.getLayout()==null) return;
        Layout layout=prose.getLayout();
        scrollY=viewport.getScrollY();
        int top=viewport.getPaddingTop()+prose.getTop()+prose.getTotalPaddingTop();
        int first=viewport.paginated()?viewport.start():layout.getLineStart(layout.getLineForVertical(scrollY-top));
        int last=viewport.paginated()?viewport.end():layout.getLineEnd(
                layout.getLineForVertical(scrollY+viewport.getHeight()-top));
        if(first>=last || last>slice.text.length()) return;
        int start=slice.raw(first),end=slice.rawEnd(last);
        float bottom=0;
        for(Badge badge:badges) {
            if(badge.end<=start) continue;
            if(badge.end>end) break;
            int local=slice.endOffset(badge.end)-1;
            if(local<first || local>=last || slice.raw(local)!=badge.end-1) continue;
            int line=layout.getLineForOffset(local);
            float right=prose.getLeft()+prose.getTotalPaddingLeft()+layout.getLineRight(line);
            float x=right+gap;
            float y=top+layout.getLineBaseline(line)+(prose.getPaint().ascent()+prose.getPaint().descent())/2;
            if(y-size/2f<bottom || y-size/2f<scrollY+viewport.getPaddingTop()
                    || y+size/2f>scrollY+viewport.getHeight()-viewport.getPaddingBottom()) continue;
            float width=Math.max(size,ink.measureText(badge.label)+pad*2);
            boolean compact=x+width>viewport.getWidth()-gap;
            if(compact) width=gap*2;
            if(x+width>viewport.getWidth()-gap) continue;
            ink.setColor(compact?Page.GREEN:Page.SELECTED);
            if(compact) canvas.drawCircle(x+gap,y,gap,ink);
            else {
                canvas.drawRoundRect(x,y-size/2f,x+width,y+size/2f,size/2f,size/2f,ink);
                ink.setColor(Page.GREEN);
                canvas.drawText(badge.label,x+width/2,y-(ink.ascent()+ink.descent())/2,ink);
            }
            badge.bounds.set(right,y-touch,Math.max(x+width+gap,right+2*touch),y+touch);
            badge.frame=drawn;
            bottom=y+size/2f;
        }
    }

    JSONObject hit(float x,float y) {
        if(summary==null || slice==null || scrollY!=viewport.getScrollY() || !viewport.insidePage(y)) return null;
        Badge nearest=null;
        float distance=Float.MAX_VALUE;
        for(Badge badge:badges) {
            if(badge.frame!=drawn || !badge.bounds.contains(x,y+scrollY)) continue;
            float d=Math.abs(badge.bounds.centerY()-scrollY-y);
            if(d<distance) {nearest=badge;distance=d;}
        }
        return nearest==null?null:nearest.mark;
    }
}
