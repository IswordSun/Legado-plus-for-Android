// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.Bundle;
import android.text.Layout;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;

/** Window over the original selectable, spanned text. Never copy substrings at page breaks. */
final class ReaderViewport extends ScrollView {
    interface Actions {
        boolean selecting();
        boolean dismissColumnSelection();
        void turn(boolean forward);
        void edge(boolean forward);
        void scrolled();
        void tap(float x,float y);
    }
    private record Sheet(int top,int bottom,int start,int end) {}
    private final ArrayList<Sheet> sheets=new ArrayList<>();
    private final Actions actions;
    ParagraphBadges badges;
    volatile PageZoom zoom;
    private final int slop,threshold,barHeight;
    private int index,inset;
    private TextView heading,body;
    private View topBar,bottomBar;
    private boolean paged,fixed,armed,moved,atStart,atEnd;
    private float downX,downY;

    ReaderViewport(Page host,Actions actions) {
        super(host);
        this.actions=actions;
        slop=ViewConfiguration.get(host).getScaledTouchSlop();
        threshold=Math.max(2*slop,host.dp(32));
        barHeight=host.dp(ReadingStyle.HEADER);
        setSaveEnabled(false);
        setOverScrollMode(OVER_SCROLL_NEVER);
    }

    boolean vertical;
    // Keep the same stage and toolbar parent in both modes. A centred viewport
    // with exchanged axes fills the physical page after the 90-degree rotation.
    @Override protected void onMeasure(int widthSpec,int heightSpec) {
        if(vertical) super.onMeasure(heightSpec,widthSpec);
        else super.onMeasure(widthSpec,heightSpec);
    }

    int screenWidth() { return vertical?getHeight():getWidth(); }
    int screenHeight() { return vertical?getWidth():getHeight(); }

    void configure(boolean paged,boolean fixed) {
        float rotation=vertical?90:0;
        if(getRotation()!=rotation) {
            setRotation(rotation);
            requestLayout();
        }
        this.fixed=fixed;
        this.paged=paged && !fixed;
        int pad=paged || fixed?0:barHeight;
        setPadding(0,pad,0,pad==0?0:Math.round(ReadingStyle.FOOTER*getResources().getDisplayMetrics().density));
        setVerticalScrollBarEnabled(!paged && !fixed);
        sheets.clear();
        index=0;
        armed=false;
    }

    int textHeight() { return getHeight()-getPaddingTop()-getPaddingBottom(); }
    boolean paginated() { return paged && !sheets.isEmpty(); }
    int start() { return sheets.get(index).start; }
    int end() { return sheets.get(index).end; }
    int number() { return index+1; }
    int total() { return sheets.size(); }

    // An inline TOC anchor can share a sheet with the preceding chapter.
    // Keep the layout intact and count that sheet in each chapter it touches.
    record Range(int first,int limit) {
        int count() { return limit-first; }
    }

    Range range(ReaderSlice slice,int from,int until) {
        return range(sheets,slice,from,until);
    }

    private static Range range(ArrayList<Sheet> pages,ReaderSlice slice,int from,int until) {
        int first=0,limit=pages.size();
        if(from>0 && from>slice.raw(0)) {
            int at=slice.offset(from);
            while(first+1<limit && pages.get(first+1).start<=at) first++;
        }
        if(until>=0 && until<slice.rawEnd(slice.text.length())) {
            int end=slice.endOffset(until);
            while(limit>first+1 && pages.get(limit-1).start>=end) limit--;
        }
        return new Range(first,limit);
    }
    boolean insidePage(float y) {
        if(!paginated()) return true;
        Sheet sheet=sheets.get(index);
        float absolute=y+getScrollY();
        return absolute>=sheet.top && absolute<sheet.bottom;
    }

    // Both automatic wrapping and inline picture sizes come from the actual Android Layout.
    // Trailing blank lines must not generate an empty final page.
    void paginate(TextView heading,TextView body,int top,int bottom,int anchor,boolean last) {
        if(!paged || body.getLayout()==null) return;
        this.heading=heading;
        this.body=body;
        inset=top;
        int room=Math.max(1,getHeight()-top-bottom);
        sheets.clear();
        Layout h=heading.getVisibility()==VISIBLE?heading.getLayout():null;
        split(sheets,h,heading.getTop(),body.getLayout(),body.getTop(),room);
        int to=0;
        if(last) to=sheets.size()-1;
        else if(anchor>0) while(to+1<sheets.size() && sheets.get(to+1).start<=anchor) to++;
        show(to);
    }

    // The indexer uses the same line boundaries as the visible page, including
    // headings, inline art and the removal of trailing blank lines.
    static int count(Layout heading,Layout body,int gap,int room,ReaderSlice slice,int from,int until) {
        ArrayList<Sheet> pages=new ArrayList<>();
        split(pages,heading,0,body,heading==null?0:heading.getHeight()+gap,room);
        return range(pages,slice,from,until).count();
    }

    record ColumnFit(int lastStart,int pages) {}

    static ColumnFit columns(Layout body,int room) {
        ArrayList<Sheet> pages=new ArrayList<>();
        split(pages,null,0,body,0,room);
        return new ColumnFit(pages.get(pages.size()-1).start,pages.size());
    }

    private static void split(ArrayList<Sheet> sheets,Layout h,int headingTop,Layout layout,int bodyTop,int room) {
        int lines=layout.getLineCount();
        int end=layout.getText().length();
        while(end>0 && Character.isWhitespace(layout.getText().charAt(end-1))) end--;
        if(end>0) lines=layout.getLineForOffset(end-1)+1;
        else lines=1;
        int firstY=bodyTop,firstChar=0,limit=firstY;
        if(h!=null) {
            firstY=headingTop;
            for(int i=0;i<h.getLineCount();i++) {
                int y=headingTop+h.getLineTop(i);
                if(i>0 && headingTop+h.getLineBottom(i)>firstY+room) {
                    sheets.add(new Sheet(firstY,y,0,0));
                    firstY=y;
                }
            }
            limit=headingTop+h.getHeight();
        }
        RichPage.Spacing spacing=RichPage.spacing(layout.getText());
        for(int i=0;i<lines;i++) {
            int y=bodyTop+layout.getLineTop(i);
            int next=bodyTop+layout.getLineBottom(i);
            // A trailing newline creates an empty layout line. The last
            // visible line still has line spacing even at text.length().
            if(spacing!=null && i+1<layout.getLineCount()) next-=spacing.after(layout.getLineEnd(i));
            if(next>firstY+room && y>firstY) {
                // A heading may be followed by a very tall illustration.
                sheets.add(new Sheet(firstY,limit,firstChar,layout.getLineStart(i)));
                firstY=y;
                firstChar=layout.getLineStart(i);
            }
            limit=next;
        }
        sheets.add(new Sheet(firstY,limit,firstChar,layout.getText().length()));
    }

    private void show(int to) {
        index=to;
        super.scrollTo(0,Math.max(0,sheets.get(index).top-inset));
        invalidate();
    }

    boolean move(boolean forward,boolean animate) {
        int to=index+(forward?1:-1);
        if(!paginated() || to<0 || to>=sheets.size()) return false;
        animate().cancel();
        setTranslationX(0);
        setAlpha(1);
        show(to);
        if(animate && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            setTranslationX((forward?1:-1)*getWidth()*.075f);
            setAlpha(.62f);
            animate().translationX(0).alpha(1).setDuration(140).start();
        }
        return true;
    }

    // Hide the exposed tips of glyphs intersected by an overlay. Never shift
    // the page or change its break points, and allow tall art under the menu.
    void cover(View top,View bottom) {
        topBar=top;
        bottomBar=bottom;
        invalidate();
    }
    private int edge(TextView view,int y,boolean upper) {
        Layout layout=view.getLayout();
        if(layout==null || view.getVisibility()!=VISIBLE || y<=view.getTop() || y>=view.getBottom()) return y;
        int i=layout.getLineForVertical(y-view.getTop());
        int a=view.getTop()+layout.getLineTop(i),b=view.getTop()+layout.getLineBottom(i);
        if(y<=a || y>=b || b-a>view.getTextSize()*3) return y;
        return upper?b:a;
    }
    @Override protected void dispatchDraw(Canvas canvas) {
        if(fixed && zoom!=null && zoom.zoomed()) {
            int saved=canvas.save();
            if(!zoom.draw(canvas)) super.dispatchDraw(canvas);
            zoom.drawHit(canvas);
            canvas.restoreToCount(saved);
            return;
        }
        if(!paginated()) {
            super.dispatchDraw(canvas);
            if(fixed && zoom!=null) zoom.drawHit(canvas);
            if(badges!=null && topBar==null) badges.draw(canvas);
            return;
        }
        Sheet sheet=sheets.get(index);
        int saved=canvas.save();
        canvas.clipRect(0,sheet.top,getWidth(),sheet.bottom);
        if(topBar!=null && !vertical) {
            int top=getScrollY()+topBar.getBottom();
            int bottom=getScrollY()+(bottomBar==null?getHeight():bottomBar.getTop());
            canvas.clipRect(0,edge(body,edge(heading,top,true),true),getWidth(),edge(body,edge(heading,bottom,false),false));
        }
        super.dispatchDraw(canvas);
        if(badges!=null && topBar==null) badges.draw(canvas);
        canvas.restoreToCount(saved);
    }

    // A selectable TextView requests that Android bring its cursor into view after a tap.
    // ScrollView can animate that request through onOverScrolled, bypassing scrollTo.
    // Only show() owns the vertical offset of a paginated document.
    @Override public boolean requestChildRectangleOnScreen(View child,Rect rect,boolean immediate) {
        if(paged || fixed || !actions.selecting()) return false;
        return super.requestChildRectangleOnScreen(child,rect,immediate);
    }
    @Override protected void onOverScrolled(int x,int y,boolean clampedX,boolean clampedY) {
        if(paged) return;
        int before=getScrollY();
        super.onOverScrolled(x,y,clampedX,clampedY);
        // Drag and fling pass here. Anchor restoration and image reflow use scrollTo.
        if(!fixed && before!=getScrollY()) actions.scrolled();
    }
    @Override public void scrollTo(int x,int y) { if(!paged) super.scrollTo(x,y); }
    @Override public boolean onInterceptTouchEvent(MotionEvent e) {
        return !paged && !fixed && super.onInterceptTouchEvent(e);
    }
    @Override public boolean onTouchEvent(MotionEvent e) {
        return paged || fixed || super.onTouchEvent(e);
    }
    @Override public boolean performAccessibilityAction(int action,Bundle arguments) {
        if((paged || fixed) && (action==AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ||
                action==AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
            actions.turn(action==AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
            return true;
        }
        return super.performAccessibilityAction(action,arguments);
    }
    @Override public boolean dispatchTouchEvent(MotionEvent e) {
        if(fixed) return super.dispatchTouchEvent(e);
        int what=e.getActionMasked();
        if(what==MotionEvent.ACTION_DOWN) {
            armed=!actions.selecting();
            if(!armed && vertical && actions.dismissColumnSelection()) return true;
            moved=false;
            atStart=atEnd=!paged;
            downX=e.getX(); downY=e.getY();
        }
        if(e.getPointerCount()!=1 || what==MotionEvent.ACTION_CANCEL || actions.selecting()) armed=false;
        float dx=e.getX()-downX,dy=e.getY()-downY;
        if(Math.max(Math.abs(dx),Math.abs(dy))>slop) moved=true;
        // Only a fresh drag at the boundary may turn. A fling that arrives
        // there, or a drag that goes into the chapter and back, must stop.
        if(armed && !paged) {
            if(atStart && canScrollVertically(-1)) atStart=false;
            if(atEnd && canScrollVertically(1)) atEnd=false;
            if(what==MotionEvent.ACTION_UP && (dy<0?atEnd:atStart) &&
                    Math.abs(dy)>Math.max(threshold,Math.abs(dx)*1.25f)) {
                armed=false;
                MotionEvent cancel=MotionEvent.obtain(e);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                super.dispatchTouchEvent(cancel);
                cancel.recycle();
                actions.edge(dy<0);
                return true;
            }
        }
        boolean handled=super.dispatchTouchEvent(e);
        if(armed && what==MotionEvent.ACTION_UP && !actions.selecting()) {
            armed=false;
            if(vertical && paged && Math.abs(dy)>Math.max(threshold,Math.abs(dx)*1.25f)) actions.turn(dy>0);
            else if(!vertical && paged && Math.abs(dx)>Math.max(threshold,Math.abs(dy)*1.25f)) actions.turn(dx<0);
            else if(!moved && e.getEventTime()-e.getDownTime()<ViewConfiguration.getLongPressTimeout())
                actions.tap(e.getX(),e.getY());
        }
        // Keep the gesture even in the blank area below a short chapter.
        return handled || (!paged && armed && what==MotionEvent.ACTION_DOWN);
    }
}
