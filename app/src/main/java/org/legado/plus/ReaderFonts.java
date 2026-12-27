// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.graphics.Typeface;
import android.util.LruCache;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** A page references only fonts selected by the native EPUB cascade. File
 * loading happens while building the page, never in a TextPaint callback. */
final class ReaderFonts {
    private static final int FIRST=32, FAMILIES=16, MAX_FILE=24<<20;
    private static final Pattern NAME=Pattern.compile("[a-f0-9]{32}[.]font");
    private static final Pattern BOOK=Pattern.compile("[a-f0-9]{64}[.]publication");
    private static final class Cached {
        final Typeface face;
        final int bytes;
        Cached(Typeface face,int bytes) { this.face=face; this.bytes=bytes; }
    }
    private static final LruCache<String,Cached> CACHE=new LruCache<String,Cached>(32<<20) {
        @Override protected int sizeOf(String key,Cached value) { return value.bytes; }
    };

    private static final class Entry {
        final int family,weight;
        final boolean italic;
        final File path;
        boolean failed;
        Entry(int family,int weight,boolean italic,File path) {
            this.family=family;
            this.weight=weight;
            this.italic=italic;
            this.path=path;
        }
        Typeface load() {
            String key=path.getPath()+"#"+weight+(italic?"i":"n");
            Cached cached=CACHE.get(key);
            if(cached!=null) return cached.face;
            try {
                if(Files.isRegularFile(path.toPath(),LinkOption.NOFOLLOW_LINKS)
                        && path.equals(path.getCanonicalFile())) {
                    long size=path.length();
                    if(size>=12 && size<=MAX_FILE) {
                        Typeface value=new Typeface.Builder(path).setWeight(weight).setItalic(italic).build();
                        if(value!=null) {
                            CACHE.put(key,new Cached(value,(int)size));
                            return value;
                        }
                    }
                }
            } catch(IOException | RuntimeException unavailable) {
                // A bad face or an expired temporary book must not block reading.
            }
            failed=true;
            return null;
        }
    }

    private final List<Entry> entries=new ArrayList<>();
    private final Typeface[] selected=new Typeface[FAMILIES*4];

    ReaderFonts(JSONObject page) {
        JSONArray faces=page.optJSONArray("fonts");
        if(faces==null || faces.length()>32) return;
        // Publication supplies the root independently of all EPUB/CSS paths.
        File dir=new File(page.optString("fontRoot",""));
        File parent=dir.getParentFile();
        if(!dir.isAbsolute() || !"fonts".equals(dir.getName()) || parent==null ||
                !BOOK.matcher(parent.getName()).matches()) return;
        try {
            if(!Files.isDirectory(dir.toPath(),LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(parent.toPath())) return;
            dir=dir.getCanonicalFile();
        } catch(IOException | SecurityException inaccessible) {return;}
        for(int i=0;i<faces.length();i++) {
            JSONObject row=faces.optJSONObject(i);
            if(row==null) continue;
            int family=row.optInt("family"),weight=row.optInt("weight");
            String file=row.optString("file","");
            if(family<FIRST || family>=FIRST+FAMILIES || weight<1 || weight>1000 ||
                    !NAME.matcher(file).matches()) continue;
            entries.add(new Entry(family,weight,row.optBoolean("italic"),new File(dir,file)));
        }
    }

    Typeface face(int family,int style) {
        if(family<FIRST || family>=FIRST+FAMILIES || entries.isEmpty()) return null;
        int slot=(family-FIRST)*4+(style&Typeface.BOLD_ITALIC);
        if(selected[slot]!=null) return selected[slot];
        int weight=(style&Typeface.BOLD)!=0?700:400;
        boolean italic=(style&Typeface.ITALIC)!=0;
        for(;;) {
            Entry best=null;
            int score=Integer.MAX_VALUE;
            for(Entry f:entries) {
                if(f.family!=family || f.failed) continue;
                int d=Math.abs(f.weight-weight)+(f.italic==italic?0:1000);
                if(d<=score) {best=f;score=d;}
            }
            if(best==null) return null;
            Typeface face=best.load();
            if(face!=null) return selected[slot]=face;
        }
    }
}
