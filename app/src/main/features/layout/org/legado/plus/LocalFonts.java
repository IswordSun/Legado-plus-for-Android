// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.LruCache;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/** IDs are stable across imports and theme slots. Never retain a document URI. */
final class LocalFonts {
    static final int LIMIT=64<<20;
    private static final LruCache<Integer,Typeface> cache=new LruCache<>(4);
    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("local-fonts",Context.MODE_PRIVATE);
    }
    static File file(Context c,int id) {
        return new File(c.getNoBackupFilesDir(),"reader-font-"+id);
    }
    static String name(Context c,int id) {
        if(id==ReadingStyle.WENKAI) return "霞鹜文楷";
        if(id==ReadingStyle.SOURCE_HAN) return "思源黑体";
        return id<ReadingStyle.FONTS.length?ReadingStyle.FONTS[id]:
                prefs(c).getString("name"+id,"字体不可用");
    }
    static boolean available(Context c,int id) {
        return prefs(c).contains("name"+id) && file(c,id).isFile();
    }
    static List<Integer> ids(Context c) {
        List<Integer> ids=new ArrayList<>();
        ids.add(ReadingStyle.WENKAI);
        ids.add(ReadingStyle.SOURCE_HAN);
        int count=prefs(c).getInt("count",0);
        for(int i=0;i<ReadingStyle.FONTS.length+count;i++)
            if(i<ReadingStyle.FONTS.length || file(c,i).isFile()) ids.add(i);
        return ids;
    }
    static Typeface face(Context c,int id) {
        Typeface hit=cache.get(id);
        if(hit!=null) return hit;
        Typeface value=switch(id) {
            case ReadingStyle.WENKAI -> new Typeface.Builder(c.getAssets(),"fonts/LXGWWenKai-Regular.ttf").build();
            case ReadingStyle.SOURCE_HAN -> new Typeface.Builder(c.getAssets(),"fonts/SourceHanSansSC-Normal.otf")
                    .setWeight(400).setItalic(false).build();
            default -> new Typeface.Builder(file(c,id)).build();
        };
        if(value!=null) cache.put(id,value);
        return value==null?Typeface.DEFAULT:value;
    }
    // A supplementary font often has no common Han glyphs. Keep it separate
    // from the chosen body font, even after cancelling the font preview.
    private static volatile Typeface[] extraHan=new Typeface[0];
    private static boolean checked;
    static boolean isSupplement(String name) {
        return "CJK-Fallback".equalsIgnoreCase(name) || "HanaMinB".equalsIgnoreCase(name);
    }
    static android.graphics.Paint glyphPaint(android.graphics.Paint base,int cp) {
        if(cp<0x20000 || cp>0x323af) return base;
        Typeface[] fonts=extraHan;
        if(fonts.length==0) return base;
        String letter=new String(Character.toChars(cp));
        if(base.hasGlyph(letter)) return base;
        android.graphics.Paint candidate=new android.graphics.Paint(base);
        for(Typeface face:fonts) {
            candidate.setTypeface(face);
            if(candidate.hasGlyph(letter)) return candidate;
        }
        return base;
    }
    static synchronized void prepareSupplement(Context c) {
        if(checked) return;
        checked=true;
        SharedPreferences store=prefs(c);
        int first=ReadingStyle.FONTS.length;
        // Same order as Kindle. Keep only the newest file for each slot.
        Typeface custom=null,hana=null;
        for(int id=first+store.getInt("count",0)-1;id>=first && (custom==null || hana==null);id--) {
            String name=store.getString("name"+id,"");
            if(!isSupplement(name) || !file(c,id).isFile()) continue;
            if(custom==null && "CJK-Fallback".equalsIgnoreCase(name)) custom=face(c,id);
            if(hana==null && "HanaMinB".equalsIgnoreCase(name)) hana=face(c,id);
        }
        List<Typeface> fonts=new ArrayList<>(3);
        if(custom!=null) fonts.add(custom);
        if(hana!=null) fonts.add(hana);
        // Last resort only. Do not replace user faces or change line metrics.
        Typeface bundled=new Typeface.Builder(c.getAssets(),"fonts/LegadoRareHan.ttf").build();
        if(bundled!=null) fonts.add(bundled);
        extraHan=fonts.toArray(new Typeface[0]);
    }
    static int install(Context c,Uri uri) throws Exception {
        if(!"content".equals(uri.getScheme())) throw new IOException();
        String name="";
        var resolver=c.getContentResolver();
        try(var cursor=resolver.query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)) {
            if(cursor!=null && cursor.moveToFirst() && !cursor.isNull(0))
                name=cursor.getString(0);
        }
        try(InputStream in=resolver.openInputStream(uri)) {
            if(in==null) throw new IOException();
            return install(c,name,in);
        }
    }
    static synchronized int install(Context c,String label,InputStream in) throws Exception {
        String name=label.replaceFirst("(?i)\\.(ttf|otf|ttc)$","")
                .replaceAll("[\\p{Cc}\\p{Cf}]","").trim();
        if(name.length()>80) name=name.substring(0,80);
        File tmp=File.createTempFile("font-",".tmp",c.getNoBackupFilesDir());
        try {
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            try(FileOutputStream out=new FileOutputStream(tmp)) {
                byte[] buf=new byte[32768];
                int total=0;
                for(int n;(n=in.read(buf))!=-1;) {
                    if((total+=n)>LIMIT) throw new IOException();
                    digest.update(buf,0,n);
                    out.write(buf,0,n);
                }
                if(total<12) throw new IOException();
                out.getFD().sync();
            }
            String hash=Wire.hex(digest.digest());
            SharedPreferences store=prefs(c);
            int count=store.getInt("count",0),next=ReadingStyle.FONTS.length+count;
            int id=store.getInt(hash,next);
            if(id!=next && file(c,id).isFile()) return id;
            Typeface face=new Typeface.Builder(tmp).build();
            if(face==null || !tmp.renameTo(file(c,id))) throw new IOException();
            if(!store.edit().putString("name"+id,name.isEmpty()?"本地字体 "+id:name)
                    .putInt(hash,id).putInt("count",id==next?count+1:count).commit())
                throw new IOException();
            cache.put(id,face);
            if(isSupplement(name)) {
                checked=false;
                prepareSupplement(c);
            }
            return id;
        } finally { tmp.delete(); }
    }
}
