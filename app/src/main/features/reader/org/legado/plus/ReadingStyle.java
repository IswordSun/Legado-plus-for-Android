// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.graphics.Typeface;
import android.os.Build;
import android.util.TypedValue;
import android.widget.TextView;

/** Device-local typography only. Store logical dimensions, never display pixels
 * or book/sync metadata. Font sizes are sp; spacing and margins are dp. */
record ReadingStyle(int font,int size,int weight,int line,int paragraph,
                    int margin,int top,int bottom,boolean indent,boolean skipBlank) {
    // IDs 0..3 and 4+ already identify system and imported faces in saved themes.
    static final int WENKAI=-1,SOURCE_HAN=-2;
    static final String[] FONTS={"系统默认","无衬线","衬线","等宽"};
    static final String[] PRESETS={"经典","紧凑","大字"};
    private static final String STORE="reader-typography";
    private static final String CURRENT="current";

    ReadingStyle {
        if(font<SOURCE_HAN || size<12 || size>42 || weight<0 || weight>6 ||
                line<0 || line>24 || paragraph<0 || paragraph>36 || margin<4 || margin>52 ||
                top<0 || top>60 || bottom<0 || bottom>60)
            throw new IllegalArgumentException("排版参数超出范围");
    }

    static ReadingStyle preset(int index,int font) {
        return switch(index) {
            case 0 -> new ReadingStyle(font,19,0,5,6,22,0,8,true,false);
            case 1 -> new ReadingStyle(font,16,0,3,3,14,0,14,true,true);
            case 2 -> new ReadingStyle(font,26,2,7,9,22,0,8,true,false);
            default -> throw new IllegalArgumentException("无效的阅读主题");
        };
    }

    static ReadingStyle load(Context c) {
        ReadingStyle active=read(c,CURRENT);
        if(active!=null) return active;
        // Existing installations used a single size preference. Keep their
        // chosen size and original unindented layout until the first apply.
        int sp;
        try { sp=c.getSharedPreferences("home",Context.MODE_PRIVATE).getInt("size",0); }
        catch(ClassCastException invalid) { sp=0; }
        if(sp>=16 && sp<=28)
            return new ReadingStyle(WENKAI,sp,0,5+Math.round(.23f*sp),0,22,0,8,false,false);
        return preset(0,WENKAI);
    }

    static ReadingStyle slot(Context c,int index) {
        return index<0 || index>=3?null:read(c,"slot-"+index);
    }
    static boolean saveSlot(Context c,int index,ReadingStyle value) {
        return index>=0 && index<3 && write(c,"slot-"+index,value);
    }
    boolean save(Context c) { return write(c,CURRENT,this); }

    private static ReadingStyle read(Context c,String key) {
        try {
            String value=c.getSharedPreferences(STORE,Context.MODE_PRIVATE).getString(key,null);
            if(value==null || value.length()>64) return null;
            String[] parts=value.split(",",-1);
            if(parts.length!=11 || !("1".equals(parts[0]) || "2".equals(parts[0]) || "3".equals(parts[0]))) return null;
            int[] v=new int[10];
            for(int i=0;i<v.length;i++) v[i]=Integer.parseInt(parts[i+1]);
            // Preserve the old visible gap. v1 included both bars, v2 only the header.
            if(v[6]<0 || v[6]>60 || v[7]<0 || v[7]>60) return null;
            if(!"3".equals(parts[0])) v[6]=Math.max(0,v[6]-HEADER);
            if("1".equals(parts[0])) v[7]=Math.max(0,v[7]-FOOTER);
            if(v[0]>=FONTS.length && !LocalFonts.available(c,v[0])) v[0]=WENKAI;
            if(v[8]<0 || v[8]>1 || v[9]<0 || v[9]>1) return null;
            return new ReadingStyle(v[0],v[1],v[2],v[3],v[4],v[5],v[6],v[7],v[8]==1,v[9]==1);
        } catch(ClassCastException | IllegalArgumentException bad) { return null; }
    }
    private String encoded() {
        return "3,"+font+","+size+","+weight+","+line+","+paragraph+","+margin+","+top+","+bottom+
                ","+(indent?1:0)+","+(skipBlank?1:0);
    }
    private static boolean write(Context c,String key,ReadingStyle value) {
        var prefs=c.getSharedPreferences(STORE,Context.MODE_PRIVATE);
        ReadingStyle old=read(c,key);
        if(prefs.edit().putString(key,value==null?null:value.encoded()).commit()) return true;
        // A failed commit can already have published the edit in memory.
        prefs.edit().putString(key,old==null?null:old.encoded()).apply();
        return false;
    }

    Typeface face() { return face(null); }
    Typeface face(Context c) {
        Typeface base=c!=null && (font<0 || font>=FONTS.length)?LocalFonts.face(c,font):switch(font) {
            case 1 -> Typeface.SANS_SERIF;
            case 2 -> Typeface.SERIF;
            case 3 -> Typeface.MONOSPACE;
            default -> Typeface.DEFAULT;
        };
        return weighted(base);
    }

    Typeface weighted(Typeface base) {
        if(weight==0) return base;
        return Build.VERSION.SDK_INT>=28?Typeface.create(base,400+weight*80,false):
                Typeface.create(base,weight>=2?Typeface.BOLD:Typeface.NORMAL);
    }

    float em(Context c) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,size,c.getResources().getDisplayMetrics());
    }

    int px(int value,float em) {
        return Math.round(value*em/size);
    }

    static final int HEADER=30, FOOTER=24, HEADING_GAP=5;
    int verticalInset(boolean upper,int height,float density) {
        int bar=Math.round((upper?HEADER:FOOTER)*density);
        return bar+Math.min(Math.round((upper?top:bottom)*density),height/5);
    }

    int inset(Page page,int width) {
        // Limit long tablet lines while leaving room for at least a few
        // characters at maximum font size on a narrow phone.
        int padding=Math.max(page.dp(margin),(width-page.dp(640))/2);
        int minimum=Math.min(Math.round(em(page)*5),Math.max(1,width-page.dp(8)));
        return Math.min(padding,Math.max(0,(width-minimum)/2));
    }

    void applyTo(TextView body) {
        body.setTypeface(face(body.getContext()));
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP,size);
        body.setLineSpacing(Math.round(line*body.getResources().getDisplayMetrics().density),1);
    }
}
