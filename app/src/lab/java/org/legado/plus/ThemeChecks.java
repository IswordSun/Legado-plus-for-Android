// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.TextPaint;
import android.text.style.LeadingMarginSpan;
import android.text.style.LineHeightSpan;
import android.text.style.MetricAffectingSpan;
import android.text.style.ReplacementSpan;
import android.widget.TextView;
import android.view.GestureDetector;
import android.view.MotionEvent;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Generated in memory only. Exercise the production projection and Android spans. */
final class ThemeChecks {
    private static final ReadingStyle STYLE=new ReadingStyle(0,19,6,5,6,22,26,42,true,true);
    private static final float EM=32;

    private static void require(boolean ok,String reason) {
        if(!ok) throw new IllegalStateException("theme: "+reason);
    }

    private static TxtPosition position(String text) {
        return new TxtPosition("sample",0,"标题",text,true);
    }

    private static JSONObject range(TxtPosition p,String literal) throws Exception {
        int i=p.body.indexOf(literal);
        require(i>=0,"sample");
        return new JSONObject().put("start",p.bytes(i)).put("end",p.bytes(i+literal.length()));
    }

    private static RichPage page(TxtPosition p,JSONObject data,int at,ReaderImages media,ReadingStyle style) {
        ChapterStops.Section part=new ChapterStops(1,null,i->i).resolve(0,p,data);
        OnlineArt.Image missing=new OnlineArt.Image("",false);
        return new RichPage(p,data,at,"标题",800,1200,32,EM,media,null,part,
                new OnlineArt.Image[]{missing,missing},style);
    }

    private static int margin(RichPage page,String literal) {
        int i=page.slice.text.indexOf(literal);
        require(i>=0,"paragraph");
        int result=0;
        for(LeadingMarginSpan span:page.content.getSpans(i,i+1,LeadingMarginSpan.class)) {
            require(span.getLeadingMargin(false)==0,"wrapped margin");
            result+=span.getLeadingMargin(true);
        }
        return result;
    }

    private static int gap(RichPage page,int end) {
        Paint.FontMetricsInt metrics=new Paint.FontMetricsInt();
        for(LineHeightSpan span:page.content.getSpans(0,page.content.length(),LineHeightSpan.class))
            span.chooseHeight(page.content,0,end,0,0,metrics);
        return metrics.descent;
    }

    private static void rich(ReaderImages media) throws Exception {
        String raw="\n　 \n标题\n\n甲🌊乙[1]\n\t\n脚注正文\n\n居中\n　原缩进\n已有缩进\n【图片】\n尾段";
        TxtPosition p=position(raw);
        int at=raw.indexOf("乙");
        JSONObject art=new JSONObject().put("offset",p.bytes(at));
        JSONObject data=new JSONObject()
                .put("hidden",new JSONArray().put(range(p,"脚注正文")))
                .put("notes",new JSONArray().put(range(p,"[1]").put("text","脚注正文")))
                .put("illustrations",new JSONArray().put(art).put(art))
                .put("images",new JSONArray().put(range(p,"【图片】")))
                .put("blocks",new JSONArray().put(range(p,"标题").put("kind",1))
                        .put(range(p,"居中").put("align",0).put("scale",1000))
                        .put(range(p,"已有缩进").put("indent",1001)))
                .put("styles",new JSONArray().put(range(p,"尾段").put("family",4).put("flags",8)));
        RichPage view=page(p,data,0,media,STYLE);
        ReaderSlice s=view.slice;
        var ranges=ChapterStops.Ranges.SINGLE;
        var preview=new ProgressPreview.Page(p,ranges,true,ReaderSlice.exclusions(p,data));
        require(preview.at(raw.indexOf("甲"),"").text().equals("甲🌊乙"),"preview before footnote");
        require(preview.at(raw.indexOf("[1]"),"").text().startsWith("居中"),"preview skips note");
        require(preview.at(raw.indexOf("【"),"").text().equals("尾段"),"preview skips picture");
        var pieces=s.excerpts(p,ranges,raw.indexOf("甲"),raw.length());
        require(pieces.size()==3 &&
                raw.substring(pieces.get(0).start(),pieces.get(0).end()).equals("甲🌊乙") &&
                raw.substring(pieces.get(1).start(),pieces.get(1).end()).equals("居中\n　原缩进\n已有缩进") &&
                raw.substring(pieces.get(2).start(),pieces.get(2).end()).equals("尾段"),"visible quotes");
        require(s.excerptEnd(ranges,raw.indexOf("标题"),raw.length())==raw.indexOf("[1]") &&
                s.excerpts(p,ranges,raw.indexOf("【"),raw.indexOf("尾段")).isEmpty(),"bookmark boundary");
        String expected="标题\n甲🌊\n\ufffc\n\ufffc\n乙[1]\n居中\n　原缩进\n已有缩进\n【图片】\n尾段";
        require(s.text.equals(expected) && expected.contentEquals(view.content),"mixed text");
        require(s.bookmark(0)==raw.indexOf("标题") && s.contains(s.bookmark(0)),"initial bookmark");
        require(s.bookmark(raw.indexOf('\t'))==raw.indexOf("居中"),"blank bookmark");
        require(!s.contains(raw.indexOf("脚注正文")),"hidden definition");
        int before=s.endOffset(at),after=s.offset(at);
        require(s.text.substring(before,after).equals("\n\ufffc\n\ufffc\n"),"two pictures");
        for(int i=before;i<=after;i++) require(s.raw(i)==at && s.rawEnd(i)==at,"inserted anchor");
        for(String piece:new String[]{"标题","甲🌊","乙[1]","居中","　原缩进","已有缩进","【图片】","尾段"}) {
            int a=raw.indexOf(piece),b=a+piece.length();
            int x=s.text.indexOf(piece),y=x+piece.length();
            require(s.offset(a)==x && s.raw(x)==a && s.endOffset(b)==y && s.rawEnd(y)==b,"range "+piece);
        }
        require(view.content.getSpans(0,s.text.length(),ReplacementSpan.class).length==4,"picture and note spans");
        for(String skip:new String[]{"标题","乙","居中","　原缩进","【图片】","\ufffc"})
            require(margin(view,skip)==0,"unexpected indent "+skip);
        require(margin(view,"甲")==64 && margin(view,"尾段")==64 && margin(view,"已有缩进")==32,"margins");
        require(gap(view,s.text.indexOf("居中"))+Math.round(STYLE.line()*media.density())==Math.round(STYLE.paragraph()*media.density()),"paragraph gap");
        require(gap(view,before+1)==0 && gap(view,before)==0 && gap(view,s.text.length())==0,"extra gap");
        int tail=s.text.indexOf("尾段");
        TextPaint paint=new TextPaint();
        paint.setTypeface(STYLE.face());
        for(var format:view.content.getSpans(tail,tail+1,MetricAffectingSpan.class)) format.updateMeasureState(paint);
        require(paint.getTypeface().equals(Typeface.MONOSPACE),"local face and weight");
        RichPage legacy=page(p,data,at,media,null);
        require(legacy.slice.text.startsWith("\n　 \n标题\n\n") && margin(legacy,"甲")==0,"legacy defaults");
        require(raw.equals(p.raw) && p.bytes(at)==art.getInt("offset"),"source changed");
    }

    private static void windows(ReaderImages media) throws Exception {
        passage();
        StringBuilder lines=new StringBuilder();
        for(int i=0;i<33000;i++) lines.append("河\n　\n");
        TxtPosition p=position(lines.toString());
        JSONObject data=new JSONObject();
        ReaderSlice a=new ReaderSlice(p,data,0,true);
        ReaderSlice b=new ReaderSlice(p,data,a.next,true);
        require(a.text.length()==24000 && a.next==48000 && b.previous==0 && b.raw(0)==a.next,"blank windows");
        require(a.rawEnd(a.text.length())==47998 && b.offset(48002)==2,"window endpoints");

        lines.setLength(0);
        for(int i=0;i<24002;i++) lines.append("雨");
        lines.append("\n新段");
        RichPage continuation=page(position(lines.toString()),data,24001,media,STYLE);
        require(margin(continuation,"雨")==0 && margin(continuation,"新段")==64,"continuation indent");
        lines.setLength(0);
        for(int i=0;i<256;i++) lines.append('\n');
        lines.append("尾\n\n");
        ReaderSlice sparse=new ReaderSlice(position(lines.toString()),data,0,true);
        require(sparse.text.equals("尾\n") && sparse.raw(0)==256 && sparse.bookmark(258)==257,"adjacent blank runs");

        TxtPosition anchored=position("上\n\n\n下");
        data.put("illustrations",new JSONArray().put(new JSONObject().put("offset",anchored.bytes(2))));
        ReaderSlice mixed=new ReaderSlice(anchored,data,0,true);
        require(mixed.text.equals("上\n\ufffc\n下") && mixed.raw(2)==2 && mixed.raw(4)==4,"blank with picture");
    }

    private static void passage() throws Exception {
        TxtPosition p=position("河".repeat(23999)+"岸🌙落日"+"b".repeat(2100));
        var doc=new JSONObject();
        var section=new ChapterStops(1,null,i->i).resolve(0,p,doc);
        var left=new ReaderSlice(p,doc,0);
        var right=new ReaderSlice(p,doc,24000);
        var f=left.passage(p,section,23999,24000,true);
        require(f.base()==23999 && f.text().startsWith("岸🌙落日") && ReaderPassagePanel.first(f)==3 &&
                p.bytes(f.base()+f.text().length())-p.bytes(f.base())==2048,"forward quote");
        require(left.passage(p,section,23000,23001,true)==null,"quote limit");
        var b=right.passage(p,section,0,2,false);
        require(b.text().substring(ReaderPassagePanel.first(b)).equals("岸🌙"),"reverse quote");
        doc.put("hidden",new JSONArray().put(range(p,"落日")));
        var hidden=new ReaderSlice(p,doc,0);
        require(hidden.passage(p,section,23999,24000,true).text().equals("岸🌙"),"hidden note");
        var nav=new JSONArray().put(new JSONObject().put("chapter",0))
                .put(new JSONObject().put("chapter",0).put("fragment","two"));
        doc.put("anchors",new JSONArray().put(new JSONObject().put("id","two").put("start",p.bytes(24000))));
        var split=new ChapterStops(1,nav,i->i).resolve(0,p,doc);
        var preview=new ProgressPreview.Page(p,split,true,ReaderSlice.exclusions(p,doc));
        require(preview.at(23999,"").text().equals("岸") && preview.at(24000,"").text().equals("🌙"),"preview chapter end");
        require(left.excerptEnd(split,23999,24002)==24000 &&
                left.excerpts(p,split,23999,24002).size()==2,"inline chapter quotes");
        require(left.passage(p,split,23999,24000,true)==null &&
                right.passage(p,split,0,2,false)==null,"chapter boundary");
    }

    private static void margins(Context c) {
        for(float scale:new float[]{1f,2f,2.625f,3f}) {
            for(int gap=0;gap<=60;gap++) {
                ReadingStyle style=new ReadingStyle(0,19,0,5,6,22,gap,60-gap,true,false);
                require(style.verticalInset(true,2000,scale)==Math.round(30*scale)+Math.round(gap*scale),"top gap");
                require(style.verticalInset(false,2000,scale)==Math.round(24*scale)+Math.round((60-gap)*scale),"bottom gap");
            }
        }
        // Use a lab-only preferences file for serialized current and slot fixtures.
        Context isolated=new android.content.ContextWrapper(c) {
            @Override public android.content.SharedPreferences getSharedPreferences(String name,int mode) {
                return super.getSharedPreferences("theme-check-"+name,mode);
            }
        };
        var store=isolated.getSharedPreferences("reader-typography",Context.MODE_PRIVATE);
        try {
            store.edit().clear().apply();
            ReadingStyle fresh=ReadingStyle.load(isolated);
            require(fresh.font()==ReadingStyle.WENKAI && fresh.face(isolated)!=Typeface.DEFAULT,"bundled face");
            require(fresh.save(isolated) && fresh.equals(ReadingStyle.load(isolated)),"bundled face round trip");
            require(ReadingStyle.FONTS.length==4,"stable imported font ids");
            ReadingStyle han=ReadingStyle.preset(0,ReadingStyle.SOURCE_HAN);
            require(han.face(isolated)!=Typeface.DEFAULT && !han.face(isolated).equals(fresh.face(isolated)),"full companion face");
            require(han.save(isolated) && han.equals(ReadingStyle.load(isolated)),"companion round trip");
            require(!OnlineFont.sourceHanNormal(new byte[0]),"empty web font");
            byte[] name="SourceHanSansSC-Normal".getBytes(java.nio.charset.StandardCharsets.UTF_16BE);
            byte[] header=new byte[46+name.length];
            java.nio.ByteBuffer bf=java.nio.ByteBuffer.wrap(header);
            bf.putShort(4,(short)1).putInt(12,0x6e616d65).putInt(20,28).putInt(24,header.length-28);
            bf.putShort(30,(short)1).putShort(32,(short)18).putShort(34,(short)3);
            bf.putShort(40,(short)6).putShort(42,(short)name.length);
            System.arraycopy(name,0,header,46,name.length);
            require(OnlineFont.sourceHanNormal(header),"web face name");
            for(int i=0;i<header.length;i++)
                require(!OnlineFont.sourceHanNormal(java.util.Arrays.copyOf(header,i)),"truncated web name table");
            bf.putShort(44,(short)-1);
            require(!OnlineFont.sourceHanNormal(header),"out of bounds web name");
            bf.putShort(44,(short)0).putInt(20,Integer.MAX_VALUE);
            require(!OnlineFont.sourceHanNormal(header),"out of bounds name table");
            store.edit().clear().putString("current","2,0,19,0,5,6,22,26,8,1,0")
                    .putString("slot-0","1,0,16,0,3,3,14,14,38,1,1")
                    .putString("slot-1","2,0,26,2,7,9,22,51,8,1,0")
                    .putString("slot-2","2,0,26,2,7,9,22,61,8,1,0").apply();
            require(ReadingStyle.load(isolated).equals(ReadingStyle.preset(0,0)),"v2 current");
            require(ReadingStyle.slot(isolated,0).equals(ReadingStyle.preset(1,0)),"v1 slot");
            ReadingStyle large=ReadingStyle.slot(isolated,1);
            require(large.top()==21 && large.bottom()==8 && large.verticalInset(true,1640,2)==102,"v2 large gap");
            require(ReadingStyle.slot(isolated,2)==null,"invalid v2 gap");
            require(large.save(isolated) && large.equals(ReadingStyle.load(isolated)),"v3 current");
            require(ReadingStyle.saveSlot(isolated,1,large) && large.equals(ReadingStyle.slot(isolated,1)),"v3 slot");
        } finally {store.edit().clear().apply();}
    }

    private static void pinch(PageZoom zoom,GestureDetector taps,long down,int frame,int action,int span) {
        var ids=new MotionEvent.PointerProperties[2];
        var points=new MotionEvent.PointerCoords[2];
        for(int i=0;i<2;i++) {
            ids[i]=new MotionEvent.PointerProperties();
            ids[i].id=i;
            ids[i].toolType=MotionEvent.TOOL_TYPE_FINGER;
            points[i]=new MotionEvent.PointerCoords();
            points[i].x=400+(i==0?-span:span);
            points[i].y=550;
            points[i].pressure=1;
        }
        int count=action==MotionEvent.ACTION_DOWN || action==MotionEvent.ACTION_UP?1:2;
        MotionEvent e=MotionEvent.obtain(down,down+frame*16,action,count,ids,points,0,0,1,1,0,0,
                android.view.InputDevice.SOURCE_TOUCHSCREEN,0);
        try {zoom.touch(e,taps);} finally {e.recycle();}
    }

    private static void magnify(Context c) throws Exception {
        JSONObject doc=new JSONObject().put("images",new JSONArray().put(new JSONObject().put("file","sample")));
        PageSpread frame=new PageSpread(doc,0,1,1,800,1100);
        PageZoom zoom=new PageZoom(c,frame,()->{});
        GestureDetector taps=new GestureDetector(c,new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) {return true;}
            @Override public boolean onSingleTapUp(MotionEvent e) {throw new AssertionError("pinch became a tap");}
            @Override public boolean onFling(MotionEvent a,MotionEvent b,float x,float y) {
                throw new AssertionError("pinch became a page turn");
            }
        });
        long down=android.os.SystemClock.uptimeMillis();
        pinch(zoom,taps,down,0,MotionEvent.ACTION_DOWN,60);
        pinch(zoom,taps,down,1,MotionEvent.ACTION_POINTER_DOWN | (1<<8),60);
        for(int i=2;i<=9;i++) pinch(zoom,taps,down,i,MotionEvent.ACTION_MOVE,40*i);
        pinch(zoom,taps,down,10,MotionEvent.ACTION_POINTER_UP | (1<<8),360);
        pinch(zoom,taps,down,11,MotionEvent.ACTION_UP,360);
        require(zoom.zoomed() && Math.abs(zoom.pageX(400)-400)<.01f &&
                Math.abs(zoom.pageY(550)-550)<.01f,"pinch focus");
        zoom.drag(9000,9000);
        require(zoom.pageX(0)==0 && zoom.pageY(0)==0 && zoom.pageX(800)>=200,"upper bounds");
        zoom.drag(-9000,-9000);
        require(Math.abs(zoom.pageX(800)-800)<.01 && Math.abs(zoom.pageY(1100)-1100)<.01,"lower bounds");
        var landscape=new PageZoom(c,new PageSpread(doc,0,1,1,1100,800),()->{});
        landscape.restore(zoom.location(0,0));
        require(!landscape.zoomed(),"stale crop");
        zoom.toggle();
        require(!zoom.zoomed() && zoom.pageX(400)==400,"zoom reset");
    }

    static JSONObject check(Context c) throws Exception {
        margins(c);
        FutureTask<TextView> view=new FutureTask<>(()->{magnify(c);return new TextView(c);});
        if(Looper.myLooper()==Looper.getMainLooper()) view.run();
        else new Handler(Looper.getMainLooper()).post(view);
        ReaderImages media=new ReaderImages(view.get(4,TimeUnit.SECONDS));
        try {
            rich(media);
            windows(media);
            TxtPosition p=position("\n\ufffc\n\n");
            JSONObject data=new JSONObject().put("fixed",true).put("images",new JSONArray().put(range(p,"\ufffc")));
            RichPage fixed=page(p,data,0,media,STYLE);
            require(fixed.full && fixed.slice.text.equals(p.body) && margin(fixed,"\ufffc")==0 &&
                    fixed.content.getSpans(0,p.body.length(),LineHeightSpan.class).length==0,"fixed page");
            return new JSONObject().put("ok",true).put("pinch",true).put("placements",2)
                    .put("window",24000).put("paragraphDp",6);
        } finally { media.close(); }
    }
}
