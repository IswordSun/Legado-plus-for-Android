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
    private static final int LIMIT=64<<20;
    private static final LruCache<Integer,Typeface> cache=new LruCache<>(4);
    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("local-fonts",Context.MODE_PRIVATE);
    }
    private static File file(Context c,int id) {
        return new File(c.getNoBackupFilesDir(),"reader-font-"+id);
    }
    static String name(Context c,int id) {
        return id<ReadingStyle.FONTS.length?ReadingStyle.FONTS[id]:
                prefs(c).getString("name"+id,"字体不可用");
    }
    static boolean available(Context c,int id) {
        return prefs(c).contains("name"+id) && file(c,id).isFile();
    }
    static List<Integer> ids(Context c) {
        List<Integer> ids=new ArrayList<>();
        int count=prefs(c).getInt("count",0);
        for(int i=0;i<ReadingStyle.FONTS.length+count;i++)
            if(i<ReadingStyle.FONTS.length || file(c,i).isFile()) ids.add(i);
        return ids;
    }
    static Typeface face(Context c,int id) {
        Typeface hit=cache.get(id);
        if(hit!=null) return hit;
        Typeface value=new Typeface.Builder(file(c,id)).build();
        if(value!=null) cache.put(id,value);
        return value==null?Typeface.DEFAULT:value;
    }
    static synchronized int install(Context c,Uri uri) throws Exception {
        if(!"content".equals(uri.getScheme())) throw new IOException();
        String name="";
        var resolver=c.getContentResolver();
        try(var cursor=resolver.query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)) {
            if(cursor!=null && cursor.moveToFirst() && !cursor.isNull(0))
                name=cursor.getString(0).replaceFirst("(?i)\\.(ttf|otf|ttc)$","")
                        .replaceAll("[\\p{Cc}\\p{Cf}]","").trim();
        }
        if(name.length()>80) name=name.substring(0,80);
        File tmp=File.createTempFile("font-",".tmp",c.getNoBackupFilesDir());
        try {
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            try(InputStream in=resolver.openInputStream(uri); FileOutputStream out=new FileOutputStream(tmp)) {
                if(in==null) throw new IOException();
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
            return id;
        } finally { tmp.delete(); }
    }
}
