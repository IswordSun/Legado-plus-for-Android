// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.text.Layout;
import android.text.Selection;
import android.text.Spannable;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

/** Selection endpoints in the upright reader stage, outside the rotated TextView. */
final class ColumnHandles {
    private final ReaderViewport viewport;
    private final TextView body;
    private final View tools;
    private final FrameLayout stage;
    private final Grip first,last;

    ColumnHandles(ReaderViewport viewport,TextView body,View tools) {
        this.viewport=viewport;
        this.body=body;
        this.tools=tools;
        stage=(FrameLayout)viewport.getParent();
        first=new Grip(true);
        last=new Grip(false);
    }

    void position(Layout layout,int from,int to,int origin,int inline) {
        first.place(layout,from,origin,inline);
        last.place(layout,to,origin,inline);
    }

    void remove() {
        stage.removeView(first);
        stage.removeView(last);
    }

    // A multi-column passage can fill the height of the page while its
    // endpoints occupy opposite edges. Keep both touch targets exposed.
    int freeEdge(int top,int bottom) {
        if(!first.overlaps(bottom) && !last.overlaps(bottom)) return bottom;
        if(!first.overlaps(top) && !last.overlaps(top)) return top;
        return (top+bottom)/2;
    }

    private final class Grip extends View {
        private final boolean leading;
        private final android.graphics.Paint ink=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final float unit=getResources().getDisplayMetrics().density;
        private float cross,along,downCross,downAlong;

        boolean overlaps(int y) {
            return getVisibility()==VISIBLE && getY()<y+tools.getHeight() && getY()+getHeight()>y;
        }

        Grip(boolean leading) {
            super(body.getContext());
            this.leading=leading;
            ink.setColor(Page.GREEN);
            setContentDescription(leading?"选区起点":"选区终点");
            int size=Math.round(36*unit);
            stage.addView(this,size,size);
        }

        void place(Layout layout,int at,int origin,int inline) {
            int glyph=leading?at:at-1;
            if(!viewport.paginated() || glyph<viewport.start() || glyph>=viewport.end()) {
                setVisibility(INVISIBLE);
                return;
            }
            setVisibility(VISIBLE);
            int line=layout.getLineForOffset(glyph);
            cross=(layout.getLineTop(line)+layout.getLineBottom(line))*.5f;
            along=VerticalText.boundary(layout,(Spannable)body.getText(),line,at);
            float x=viewport.screenWidth()-origin-cross;
            float y=inline+along;
            setTranslationX(x-getWidth()*.5f+(leading?12:-12)*unit);
            setTranslationY(y-getHeight()*.5f+(leading?-9:9)*unit);
        }

        @Override protected void onDraw(android.graphics.Canvas canvas) {
            float x=getWidth()*.5f,y=getHeight()*.5f;
            float dir=leading?1:-1;
            canvas.drawCircle(x,y,7*unit,ink);
            ink.setStrokeWidth(2*unit);
            canvas.drawLine(x,y,x,y+dir*9*unit,ink);
            canvas.drawLine(x,y+dir*9*unit,x-dir*17*unit,y+dir*9*unit,ink);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            switch(event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    // Preserve the initial finger-to-glyph offset. Both grips
                    // move during layout, so use screen deltas throughout.
                    downCross=cross+event.getRawX();
                    downAlong=along-event.getRawY();
                    tools.setVisibility(INVISIBLE);
                }
                case MotionEvent.ACTION_MOVE,MotionEvent.ACTION_UP -> {
                    if(event.getPointerCount()==1) drag(downCross-event.getRawX(),downAlong+event.getRawY());
                    if(event.getActionMasked()==MotionEvent.ACTION_UP) tools.setVisibility(VISIBLE);
                }
                case MotionEvent.ACTION_CANCEL -> tools.setVisibility(VISIBLE);
            }
            return true;
        }

        private void drag(float y,float x) {
            Layout layout=body.getLayout();
            if(layout==null || !viewport.paginated() || viewport.start()>=viewport.end() ||
                    !(body.getText() instanceof Spannable text)) return;
            int from=body.getSelectionStart(),to=body.getSelectionEnd();
            if(from<0 || from>=to) return;
            int line=Math.max(layout.getLineForOffset(viewport.start()),
                    Math.min(layout.getLineForOffset(viewport.end()-1),layout.getLineForVertical((int)y)));
            int stop=VerticalText.nearest(layout,text,line,x);
            if(leading) from=Math.min(stop,Character.offsetByCodePoints(text,to,-1));
            else to=Math.max(stop,Character.offsetByCodePoints(text,from,1));
            if(from!=body.getSelectionStart() || to!=body.getSelectionEnd()) {
                Selection.setSelection(text,from,to);
                body.invalidate();
            }
        }
    }
}
