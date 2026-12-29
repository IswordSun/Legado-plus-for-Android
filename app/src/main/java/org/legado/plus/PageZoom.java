// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;

/** Transform only the page. Menus, page numbers and input stay in screen coordinates. */
final class PageZoom {
    private final int width,height,first,last;
    private final Runnable changed;
    private final ScaleGestureDetector pinch;
    private float factor=1,left,top;
    private boolean multiple,fitted;
    private final Paint filter=new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect page;
    private final Paint marker=new Paint();
    private float[] hit;
    Bitmap detail;
    boolean requested;

    PageZoom(Context context,PageSpread spread,Runnable changed) {
        width=spread.width;
        height=spread.height;
        first=spread.first;
        last=spread.last;
        this.changed=changed;
        hit=spread.hit;
        marker.setColor(0x88ffbd30);
        page=new Rect(0,0,width,height-1);
        pinch=new ScaleGestureDetector(context,new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            float x,y;
            @Override public boolean onScaleBegin(ScaleGestureDetector d) {
                x=d.getFocusX();
                y=d.getFocusY();
                return true;
            }
            @Override public boolean onScale(ScaleGestureDetector d) {
                float next=Math.max(1,Math.min(4,factor*d.getScaleFactor()));
                float dx=pageX(x)*next,dy=pageY(y)*next;
                x=d.getFocusX();
                y=d.getFocusY();
                set(next,x-dx,y-dy);
                return true;
            }
        });
        pinch.setQuickScaleEnabled(false);
        pinch.setStylusScaleEnabled(false);
    }

    boolean zoomed() { return factor>1; }
    void clearHit() {
        if(hit==null) return;
        hit=null;
        changed.run();
    }
    void drawHit(Canvas canvas) {
        if(hit!=null) for(int i=0;i<hit.length;i+=4)
            canvas.drawRect(hit[i],hit[i+1],hit[i+2],hit[i+3],marker);
    }
    boolean canTurn() { return !zoomed() || fitted; }
    void fitWidth(float scale) {
        if(scale>1.01f) {
            float anchor=hit!=null && hit.length>0?height*.35f-hit[1]*scale:0;
            set(scale,width*(1-scale)/2,anchor,true);
        }
    }
    float pageX(float x) { return (x-left)/factor; }
    float pageY(float y) { return (y-top)/factor; }

    private void set(float scale,float x,float y) {
        set(scale,x,y,false);
    }
    private void set(float scale,float x,float y,boolean fit) {
        if(!Float.isFinite(scale) || !Float.isFinite(x) || !Float.isFinite(y)) return;
        fitted=fit;
        factor=scale;
        left=Math.max(width*(1-scale),Math.min(0,x));
        top=Math.max(height*(1-scale),Math.min(0,y));
        changed.run();
    }
    void toggle() {
        if(zoomed()) set(1,0,0);
        else set(2,-width/2f,-height/2f);
    }
    void drag(float dx,float dy) {
        set(factor,fitted?left:left+dx,top+dy,fitted);
    }

    // Cancel tap/fling recognition once per pinch. Lifting the last finger
    // must not turn a page, even when a pinch ended at the original size.
    void touch(MotionEvent event,android.view.GestureDetector taps) {
        if(event.getActionMasked()==MotionEvent.ACTION_DOWN) multiple=false;
        if(!multiple && event.getPointerCount()>1) {
            multiple=true;
            MotionEvent cancel=MotionEvent.obtain(event);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            taps.onTouchEvent(cancel);
            cancel.recycle();
        }
        pinch.onTouchEvent(event);
        if(!multiple) taps.onTouchEvent(event);
    }

    boolean draw(Canvas canvas) {
        canvas.translate(left,top);
        canvas.scale(factor,factor);
        if(detail==null) return false;
        canvas.drawBitmap(detail,null,page,filter);
        return true;
    }

    // A return point belongs to a particular single page or spread. Never
    // apply the crop to different leaves after a change of orientation.
    int[] location(int chapter,int offset) {
        return new int[]{chapter,offset,first,last,width,height,Float.floatToIntBits(factor),
                Float.floatToIntBits(left),Float.floatToIntBits(top)};
    }
    void restore(int[] point) {
        if(point==null || point.length!=9 || point[2]!=first || point[3]!=last ||
                point[4]!=width || point[5]!=height) return;
        float scale=Float.intBitsToFloat(point[6]);
        float x=Float.intBitsToFloat(point[7]);
        if(scale>1 && scale<=4)
            set(scale,x,Float.intBitsToFloat(point[8]),fitted && scale==factor && x==left);
    }
}
