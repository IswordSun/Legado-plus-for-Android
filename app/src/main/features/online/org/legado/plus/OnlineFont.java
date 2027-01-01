// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.graphics.Typeface;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.MetricAffectingSpan;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.json.JSONException;
import org.json.JSONObject;

/** A source-pinned OpenType face for private runs and its chapter-wide companion.
 * No conversion of stored text or selection offsets. */
final class OnlineFont {
    static final int LIMIT=2*1024*1024;
    private record Face(Typeface type,boolean sourceHan) {}
    private static final android.util.LruCache<String,Face> CACHE=new android.util.LruCache<>(2);
    static boolean special(char c) { return c>=0xe000 && c<=0xf8ff; }
    private static File file(Context c,String key) throws IOException {
        if(!key.matches("[0-9a-f]{64}")) throw new Online.Problem("网页字体校验值无效");
        return new File(new File(c.getFilesDir(),"web-fonts"),key+".otf");
    }
    private static boolean valid(byte[] data,String key) {
        if(data.length<12 || data.length>LIMIT) return false;
        int tag=java.nio.ByteBuffer.wrap(data).getInt();
        return (tag==0x4f54544f || tag==0x00010000) && TxtIndex.hex(TxtIndex.sha256().digest(data)).equals(key);
    }
    // Read only OpenType name ID 6. A matching PostScript family and cut
    // lets us use its full companion for ordinary characters in this chapter.
    // Font names are never interpreted as paths, URLs or executable rules.
    static boolean sourceHanNormal(byte[] data) {
        if(data.length<12) return false;
        ByteBuffer in=ByteBuffer.wrap(data);
        int tables=Short.toUnsignedInt(in.getShort(4));
        if(tables>256 || tables>(data.length-12)/16) return false;
        for(int table=12;table<12+16*tables;table+=16) {
            if(in.getInt(table)!=0x6e616d65) continue; // name
            int start=in.getInt(table+8),length=in.getInt(table+12);
            if(start<0 || length<6 || start>data.length-length) return false;
            int count=Short.toUnsignedInt(in.getShort(start+2));
            int strings=Short.toUnsignedInt(in.getShort(start+4));
            if(count>1024 || strings<6+count*12 || strings>length) return false;
            for(int j=0;j<count;j++) {
                int record=start+6+j*12;
                if(in.getShort(record+6)!=6) continue;
                int platform=in.getShort(record);
                if(platform!=0 && platform!=3) continue;
                int size=Short.toUnsignedInt(in.getShort(record+8));
                int offset=strings+Short.toUnsignedInt(in.getShort(record+10));
                if(size<2 || size>126 || (size&1)!=0 || offset>length-size) continue;
                String name=new String(data,start+offset,size,StandardCharsets.UTF_16BE).replace("-","");
                if("SourceHanSansSCNormal".equals(name) || "SourceHanSansCNNormal".equals(name)) return true;
            }
            return false;
        }
        return false;
    }

    private static Face load(File file,String key) {
        try {
            if(!java.nio.file.Files.isRegularFile(file.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null;
            byte[] data=OnlineBook.read(file,LIMIT);
            if(!valid(data,key)) return null;
            Face cached=CACHE.get(key);
            if(cached!=null) return cached;
            Typeface type=new Typeface.Builder(file).setWeight(400).setItalic(false).build();
            if(type==null) return null;
            Face face=new Face(type,sourceHanNormal(data));
            CACHE.put(key,face);
            return face;
        } catch(IOException | RuntimeException ignored) { return null; }
    }
    static void attach(Context c,JSONObject spec,JSONObject document,String detected) throws JSONException,IOException {
        Object rule=spec.opt("ruleContent");
        if(rule instanceof String s && s.trim().startsWith("{")) rule=new JSONObject(s);
        if(!(rule instanceof JSONObject obj) || !obj.has("webFont")) return;
        String text=document.getString("text");
        int pos=0;
        while(pos<text.length() && !special(text.charAt(pos))) pos++;
        if(pos==text.length()) return;
        JSONObject font=obj.getJSONObject("webFont");
        if(font.optBoolean("auto")) {
            org.json.JSONArray faces=font.getJSONArray("faces");
            JSONObject chosen=null;
            for(int i=0;i<faces.length() && i<16;i++) {
                JSONObject face=faces.optJSONObject(i);
                if(face!=null && !detected.isEmpty() && detected.equals(face.optString("sha256"))) {
                    chosen=face;
                    break;
                }
            }
            if(chosen==null) throw new Online.Problem("网页字体未匹配，请更新书源并刷新章节");
            font=chosen;
        }
        String key=font.getString("sha256");
        File dest=file(c,key);
        if(load(dest,key)==null) {
            byte[] bytes=OnlineRequest.webFont(c,font.getString("url"));
            if(!valid(bytes,key)) throw new Online.Problem("网页字体校验失败，请检查书源");
            OnlineBook.publish(dest,bytes);
            if(load(dest,key)==null) throw new Online.Problem("网页字体格式不支持");
        }
        document.getJSONObject("meta").put("webFontHash",key);
    }
    private final Typeface regular,face;
    final boolean sourceHan;
    private final CompanionGlyphs alternate;
    private OnlineFont(Context c,ReadingStyle style,Face web,String raw) {
        Typeface selected=style.face(c);
        Typeface companion=web.sourceHan?LocalFonts.face(c,ReadingStyle.SOURCE_HAN):null;
        alternate=companion!=null && style.font()!=ReadingStyle.SOURCE_HAN?
                CompanionGlyphs.forChapter(web.type,companion,selected,raw):null;
        sourceHan=companion!=null && alternate==null;
        regular=sourceHan?style.weighted(companion):selected;
        face=style.weighted(web.type);
    }
    boolean restyled() { return alternate!=null; }
    static OnlineFont prepare(Context c,JSONObject doc,ReadingStyle style) throws IOException {
        String key=doc.optString("webFontHash","");
        if(key.isEmpty()) return null;
        Face face=load(file(c,key),key);
        if(face==null) throw new Online.Problem("网页字体缺失，请联网刷新章节");
        return new OnlineFont(c,style,face,doc.optString("text",""));
    }
    CharSequence display(CharSequence input) {
        // Thousands of one-letter spans need an interval tree during layout.
        Spannable text=alternate==null?new SpannableString(input):new SpannableStringBuilder(input);
        if(alternate!=null && text.length()>0) {
            text.setSpan(new Glyphs(regular),0,text.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            for(int i=0;i<text.length();i++) if(special(text.charAt(i))) {
                CompanionGlyphs.Ink ink=alternate.span(text.charAt(i));
                text.setSpan(ink==null?new Glyphs(face):ink,i,i+1,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            return text;
        }
        for(int i=0;i<text.length();) {
            // A reader font may itself define unrelated private-use glyphs.
            // Always give the verified web face priority on those runs.
            boolean web=special(text.charAt(i));
            int start=i++;
            while(i<text.length() && special(text.charAt(i))==web) i++;
            text.setSpan(new Glyphs(web ? face : regular),start,i,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return text;
    }
    private static final class Glyphs extends MetricAffectingSpan {
        private final Typeface face;
        Glyphs(Typeface face) { this.face=face; }
        @Override public void updateMeasureState(TextPaint p) { p.setTypeface(face); }
        @Override public void updateDrawState(TextPaint p) { p.setTypeface(face); }
    }
}
