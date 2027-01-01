// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.MetricAffectingSpan;
import java.io.File;
import java.util.HashSet;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.HashMap;
import org.json.JSONObject;

/** Compare selected glyphs with independent Android draws of the two original
 * font files. Only aggregate counts leave this lab-only check. */
final class WebFontChecks {
    // Independently compare pairs of bitmap draws. No outline or matching
    // code from production participates in the reference drawings.
    private static final class Rasters {
        final ByteBuffer pixels=ByteBuffer.allocate(96*96);
        final MessageDigest digest=TxtIndex.sha256();
        final HashMap<String,String> pairs=new HashMap<>();
        int hits;
        String image(Bitmap bitmap) {
            pixels.rewind();
            bitmap.copyPixelsToBuffer(pixels);
            return TxtIndex.hex(digest.digest(pixels.array()));
        }
        int check(Context c,Bitmap target,TextPaint paint,Typeface styled) {
            if(pairs.isEmpty()) return 0;
            Typeface full=Typeface.createFromAsset(c.getAssets(),"fonts/SourceHanSansSC-Normal.otf");
            Canvas out=new Canvas(target);
            char[] letter=new char[1];
            TextPaint unhinted=new TextPaint(paint);
            unhinted.setTypeface(full);
            unhinted.setHinting(Paint.HINTING_OFF);
            unhinted.setLinearText(true);
            for(int i=33;i<=0x9fff && !pairs.isEmpty();i++) {
                if(i==127) i=0x4e00;
                letter[0]=(char)i;
                target.eraseColor(0);
                out.drawText(letter,0,1,16,64,unhinted);
                String ref=image(target);
                if(!pairs.containsKey(ref)) continue;
                hits++;
                paint.setTypeface(styled);
                target.eraseColor(0);
                out.drawText(letter,0,1,16,64,paint);
                if(pairs.get(ref).equals(image(target))) pairs.remove(ref);
            }
            return pairs.size();
        }
    }

    static JSONObject check(Context c,JSONObject doc) throws Exception {
        ReadingStyle style=ReadingStyle.load(c);
        String raw=doc.getString("text");
        long before=System.nanoTime();
        OnlineFont font=OnlineFont.prepare(c,doc,style);
        long prepared=System.nanoTime();
        if(font==null || style.font()!=ReadingStyle.WENKAI || style.weight()!=0)
            throw new IllegalStateException("Expected default style and a chapter with a web face");
        Typeface base=Typeface.createFromAsset(c.getAssets(),font.sourceHan?
                "fonts/SourceHanSansSC-Normal.otf":"fonts/LXGWWenKai-Regular.ttf");
        File cached=new File(c.getFilesDir(),"web-fonts/"+doc.getString("webFontHash")+".otf");
        Typeface web=Typeface.createFromFile(cached);
        long ready=System.nanoTime();
        Spanned shown=(Spanned)font.display(raw);
        long drawn=System.nanoTime();
        android.util.Log.i("LegadoFontLab","prepUs="+(prepared-before)/1000+
                " spansUs="+(drawn-ready)/1000+" chars="+raw.length());
        if(!raw.contentEquals(shown)) throw new IllegalStateException("Source offsets changed");
        int normal=0,special=0,missing=0,differences=0,alternates=0;
        Rasters rasters=new Rasters();
        HashSet<Integer> seen=new HashSet<>();
        HashSet<Integer> privateChars=new HashSet<>();
        Bitmap expected=Bitmap.createBitmap(96,96,Bitmap.Config.ALPHA_8);
        Bitmap actual=Bitmap.createBitmap(96,96,Bitmap.Config.ALPHA_8);
        Canvas reference=new Canvas(expected),rendered=new Canvas(actual);
        TextPaint paint=new TextPaint(Paint.ANTI_ALIAS_FLAG);
        paint.setTextSize(style.em(c));
        TextPaint unhinted=new TextPaint(paint);
        unhinted.setTypeface(web);
        unhinted.setHinting(Paint.HINTING_OFF);
        unhinted.setLinearText(true);
        for(int start=0,end;start<raw.length();start=end) {
            int cp=raw.codePointAt(start);
            end=start+Character.charCount(cp);
            if(Character.isWhitespace(cp)) continue;
            boolean custom=cp>=0xe000 && cp<=0xf8ff;
            if(custom) {special++;privateChars.add(cp);} else normal++;
            if(!seen.add(cp)) continue;
            String one=raw.substring(start,end);
            paint.setTypeface(custom?web:base);
            if(!paint.hasGlyph(one)) missing++;
            expected.eraseColor(0);
            reference.drawText(one,16,64,paint);
            float advance=paint.measureText(one);
            TextPaint measure=new TextPaint(paint),draw=new TextPaint(paint);
            measure.setTypeface(style.face(c));
            draw.setTypeface(style.face(c));
            CompanionGlyphs.Ink ink=null;
            for(MetricAffectingSpan span:shown.getSpans(start,end,MetricAffectingSpan.class)) {
                if(span instanceof CompanionGlyphs.Ink glyph) ink=glyph;
                span.updateMeasureState(measure);
                span.updateDrawState(draw);
            }
            actual.eraseColor(0);
            if(custom && font.restyled()) {
                if(ink==null || ink.getSize(measure,raw,start,end,null)<=0) {
                    differences++;
                    continue;
                }
                ink.draw(rendered,raw,start,end,16,0,64,96,draw);
                expected.eraseColor(0);
                reference.drawText(one,16,64,unhinted);
                rasters.pairs.put(rasters.image(expected),rasters.image(actual));
                alternates++;
            } else {
                rendered.drawText(one,16,64,draw);
                if(advance!=measure.measureText(one) || !expected.sameAs(actual)) differences++;
            }
        }
        differences+=rasters.check(c,expected,paint,base);
        return new JSONObject().put("references",rasters.hits).put("alternates",alternates).put("sourceHan",font.sourceHan).put("regular",normal).put("web",special).put("distinct",seen.size())
                .put("webDistinct",privateChars.size()).put("missing",missing).put("differences",differences);
    }
}
