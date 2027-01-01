// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.text.Spannable;
import android.text.style.ReplacementSpan;
import android.util.LruCache;
import android.util.SparseArray;
import java.util.ArrayList;
import java.util.Arrays;

/**
 * Render an alternate face for a subset of a known open type family. The
 * chapter, its offsets and the downloaded font stay untouched. Keep only
 * drawings in memory, never store a rewritten chapter or change a font file.
 */
final class CompanionGlyphs {
    private static final int EM=1000;
    private static final int LIMIT=1024;
    private record Pair(Typeface web,Typeface selected) {}
    private static final LruCache<Pair,CompanionGlyphs> CACHE=new LruCache<>(2);
    private final SparseArray<Artwork> art=new SparseArray<>();

    static synchronized CompanionGlyphs forChapter(Typeface web,Typeface reference,
                                                    Typeface selected,String text) {
        Pair key=new Pair(web,selected);
        CompanionGlyphs drawings=CACHE.get(key);
        if(drawings==null) {
            try { drawings=new CompanionGlyphs(web,reference,selected); }
            catch(RuntimeException unusable) { return null; }
            if(Thread.currentThread().isInterrupted()) return null;
            CACHE.put(key,drawings);
        }
        for(int i=0;i<text.length();i++) {
            char c=text.charAt(i);
            if(OnlineFont.special(c) && drawings.art.get(c)==null) return null;
        }
        return drawings;
    }

    // Compare drawings of both faces at their native design size. Bounds are
    // only a fast rejection test. Accept the full sequence, never a nearest
    // outline. Conflicting alternatives disqualify this form for the chapter.
    private static final class Sample {
        final char slot;
        final float[] contour;
        boolean seen;
        Sample(char slot,float[] contour) { this.slot=slot; this.contour=contour; }
    }
    private static Paint face(Typeface type) {
        Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG | Paint.LINEAR_TEXT_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        paint.setTextSize(EM);
        paint.setTypeface(type);
        paint.setHinting(Paint.HINTING_OFF);
        return paint;
    }
    private static int outline(Paint paint,char[] one,Path path,RectF bounds) {
        path.rewind();
        paint.getTextPath(one,0,1,0,0,path);
        path.computeBounds(bounds,true);
        return bounds.hashCode();
    }
    private CompanionGlyphs(Typeface web,Typeface reference,Typeface selected) {
        Paint original=face(web),base=face(reference),target=face(selected);
        SparseArray<ArrayList<Sample>> groups=new SparseArray<>();
        char[] one=new char[1];
        RectF bounds=new RectF();
        Path path=new Path();
        int count=0,points=0;
        for(char ch='\ue000';ch<='\uf8ff';ch++) {
            if((ch&255)==0 && Thread.currentThread().isInterrupted()) return;
            if(!original.hasGlyph(String.valueOf(ch))) continue;
            one[0]=ch;
            int k=outline(original,one,path,bounds);
            if(path.isEmpty()) continue;
            if(++count>LIMIT) return;
            float[] contour=path.approximate(.125f);
            points+=contour.length;
            if(points>2_000_000) return;
            ArrayList<Sample> bucket=groups.get(k);
            if(bucket==null) groups.put(k,bucket=new ArrayList<>());
            bucket.add(new Sample(ch,contour));
        }
        if(count==0) return;
        for(int i=33;i<=0x9fff;i++) {
            if(i==127) i=0x4e00;
            if((i&255)==0 && Thread.currentThread().isInterrupted()) return;
            one[0]=(char)i;
            ArrayList<Sample> bucket=groups.get(outline(base,one,path,bounds));
            if(bucket==null || path.isEmpty()) continue;
            float[] contour=path.approximate(.125f);
            for(Sample form:bucket) {
                if(!Arrays.equals(contour,form.contour)) continue;
                if(form.seen) { art.remove(form.slot); continue; }
                form.seen=true;
                if(!target.hasGlyph(String.valueOf(one[0]))) continue;
                Artwork shape=Build.VERSION.SDK_INT>=31?NativeArt.shape(target,one):VectorArt.shape(target,one);
                if(shape!=null) art.put(form.slot,shape);
            }
        }
    }

    Ink span(char c) {
        Artwork shape=art.get(c);
        return shape==null?null:new Ink(shape);
    }

    private interface Artwork {
        float ems();
        default float width(Paint paint) {
            // Minikin can round a 40.97 px em down to 40. Font metrics and
            // Math.round alone give 41. Use the live layout's ideographic em.
            return ems()*paint.measureText("田");
        }
        void draw(Canvas canvas,float x,float y,Paint paint);
    }

    // Use native glyph rasterization where available. Shapes have no text
    // payload and can be shared by every occurrence and by the page counter.
    @android.annotation.TargetApi(31)
    private static final class NativeArt implements Artwork {
        private static final ThreadLocal<float[]> POSITION=ThreadLocal.withInitial(()->new float[2]);
        final android.graphics.fonts.Font face;
        final int[] glyph;
        final float ems;
        final boolean bold;
        NativeArt(android.graphics.text.PositionedGlyphs run,Paint paint) {
            face=run.getFont(0);
            glyph=new int[]{run.getGlyphId(0)};
            ems=run.getAdvance()/EM;
            bold=Build.VERSION.SDK_INT>=35?run.getFakeBold(0):
                    paint.getTypeface().getWeight()>=600 && face.getStyle().getWeight()<600;
        }
        static Artwork shape(Paint paint,char[] one) {
            var run=android.graphics.text.TextRunShaper.shapeTextRun(one,0,1,0,1,0,0,false,paint);
            return run.glyphCount()==1 && run.getGlyphId(0)!=0 && run.getAdvance()>0?
                    new NativeArt(run,paint):null;
        }
        @Override public float ems() { return ems; }
        @Override public void draw(Canvas canvas,float x,float y,Paint paint) {
            boolean restore=bold && !paint.isFakeBoldText();
            if(restore) paint.setFakeBoldText(true);
            float[] position=POSITION.get();
            position[0]=x; position[1]=y;
            try { canvas.drawGlyphs(glyph,0,position,0,1,face,paint); }
            finally { if(restore) paint.setFakeBoldText(false); }
        }
    }

    private record VectorArt(Path path,float ems) implements Artwork {
        static Artwork shape(Paint paint,char[] one) {
            Path path=new Path();
            paint.getTextPath(one,0,1,0,0,path);
            float advance=paint.measureText(one,0,1);
            return path.isEmpty() || advance<=0?null:new VectorArt(path,advance/EM);
        }
        @Override public void draw(Canvas canvas,float x,float y,Paint paint) {
            int save=canvas.save();
            canvas.translate(x,y);
            float scale=paint.getTextSize()/EM;
            canvas.scale(scale*paint.getTextScaleX(),scale);
            canvas.drawPath(path,paint);
            canvas.restoreToCount(save);
        }
    }

    // TextLine skips ordinary character styles on a ReplacementSpan. Only
    // replace decorated occurrences in this display copy. The unmarked page
    // and layout cache share the original spans and must remain untouched.
    static void decorate(Spannable text,int from,int to,int background,boolean underline) {
        for(Ink original:text.getSpans(from,to,Ink.class)) {
            int start=text.getSpanStart(original),end=text.getSpanEnd(original);
            Ink copy=new Ink(original.shape,background==0?original.background:background,
                    original.underline || underline);
            copy.track(original.spacing,original.offset);
            text.removeSpan(original);
            text.setSpan(copy,start,end,Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }

    static final class Ink extends ReplacementSpan {
        private final Artwork shape;
        private final int background;
        private final boolean underline;
        // Set once for this occurrence on the layout worker, before publishing.
        private int spacing;
        private float offset;
        void track(int spacing,float offset) { this.spacing=spacing; this.offset=offset; }
        Ink(Artwork shape) { this(shape,0,false); }
        private Ink(Artwork shape,int background,boolean underline) {
            this.shape=shape; this.background=background; this.underline=underline;
        }
        @Override public int getSize(Paint paint,CharSequence text,int start,int end,Paint.FontMetricsInt fm) {
            if(fm!=null) paint.getFontMetricsInt(fm);
            return spacing+Math.max(1,Math.round(shape.width(paint)));
        }
        @Override public void draw(Canvas canvas,CharSequence text,int start,int end,
                                   float x,int top,int y,int bottom,Paint paint) {
            if(background==0 && !underline) {
                shape.draw(canvas,x+offset,y,paint);
                return;
            }
            float right=x+getSize(paint,text,start,end,null);
            if(background!=0) {
                int color=paint.getColor();
                paint.setColor(background);
                canvas.drawRect(x,top,right,bottom,paint);
                paint.setColor(color);
            }
            shape.draw(canvas,x+offset,y,paint);
            if(underline) {
                float pos=Build.VERSION.SDK_INT>=29?paint.getUnderlinePosition():paint.getTextSize()/9f;
                float height=Build.VERSION.SDK_INT>=29?paint.getUnderlineThickness():paint.getTextSize()/18f;
                canvas.drawRect(x,y+pos,right,y+pos+Math.max(1,height),paint);
            }
        }
    }
}
