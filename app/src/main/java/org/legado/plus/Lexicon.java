// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.util.SparseIntArray;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Read the same sorted TSV and KLD1 records as native/dictionary.c. */
final class Lexicon {
    interface Dictionary {
        String id();
        String name();
        boolean enabled();
    }
    record Hit(String term,String meaning,String source) {}
    private record Key(String text,byte[] raw,long hash) {
        Key(String text) { this(text,text.getBytes(UTF_8)); }
        private Key(String text,byte[] raw) { this(text,raw,hash(raw)); }
        static long hash(byte[] raw) {
            long h=0xcbf29ce484222325L;
            for(byte b:raw) h=(h^(b&255))*1099511628211L;
            return h;
        }
    }
    private record Candidate(Key original,Key simplified) {}
    private final ArrayList<Candidate> keys=new ArrayList<>();
    private int matched;
    private Hit hit;

    private static SparseIntArray table;
    private static synchronized SparseIntArray simplified(Context c) throws IOException {
        if(table!=null) return table;
        SparseIntArray maps=new SparseIntArray(4200);
        Pattern pair=Pattern.compile("\\{0x([a-f0-9]+), 0x([a-f0-9]+)\\}");
        try(BufferedReader in=new BufferedReader(new InputStreamReader(
                c.getAssets().open("lexicon/opencc-t2s.inc"),UTF_8))) {
            for(String s;(s=in.readLine())!=null;) {
                Matcher m=pair.matcher(s);
                while(m.find()) maps.append(Integer.parseInt(m.group(1),16),Integer.parseInt(m.group(2),16));
            }
        }
        if(maps.size()==0) throw new IOException("无法读取繁简字表");
        return table=maps;
    }

    // Keep Android's UTF-16 offsets and all source anchors valid, including astral characters.
    static String readerText(Context c,String text) throws IOException {
        SparseIntArray map=simplified(c);
        StringBuilder result=new StringBuilder(text.length());
        for(int i=0;i<text.length();) {
            int cp=text.codePointAt(i),value=map.get(cp,cp);
            result.appendCodePoint(Character.charCount(cp)==Character.charCount(value)?value:cp);
            i+=Character.charCount(cp);
        }
        return result.toString();
    }

    static String clip(String text,int limit) {
        if(text.length()*3<=limit) return text;
        byte[] bytes=text.getBytes(UTF_8);
        if(bytes.length<=limit) return text;
        while(limit>0 && (bytes[limit]&192)==128) limit--;
        return new String(bytes,0,limit,UTF_8);
    }

    private static boolean ideograph(int cp) { return cp>=0x3400 && cp<=0x3134a; }

    Lexicon(Context context,String selected,String following) throws IOException {
        String term=selected.trim();
        if(term.isEmpty() || term.length()>80 || term.getBytes(UTF_8).length>80 ||
                term.codePoints().anyMatch(cp->cp==0xfffc || Character.isISOControl(cp)))
            throw new IOException("请选择一行内的词语，最多 80 个 UTF-8 字节");
        boolean extend=term.codePointCount(0,term.length())==1 && ideograph(term.codePointAt(0));
        String text=extend?term+following.substring(0,Math.min(80,following.length())):term;
        StringBuilder orig=new StringBuilder(),simple=new StringBuilder();
        SparseIntArray maps=simplified(context);
        for(int i=0;i<text.length();) {
            int cp=text.codePointAt(i);
            if(extend && !ideograph(cp)) break;
            i+=Character.charCount(cp);
            if(cp>='A' && cp<='Z') cp+=32;
            orig.appendCodePoint(cp);
            simple.appendCodePoint(maps.get(cp,cp));
            if(!extend && i!=text.length()) continue;
            Key a=new Key(orig.toString());
            Key b=a.text.contentEquals(simple)?a:new Key(simple.toString());
            if(a.raw.length>80 || b.raw.length>80) break;
            keys.add(new Candidate(a,b));
        }
    }

    private interface Lookup { String meaning(Key key) throws IOException; }

    private void search(String title,Lookup dictionary,boolean builtin) throws IOException {
        // A later dictionary wins only for a strictly longer phrase.
        for(int i=keys.size();i>matched;i--) {
            Candidate candidate=keys.get(i-1);
            Key key=builtin?candidate.simplified:candidate.original;
            String result=dictionary.meaning(key);
            if(result==null && key!=candidate.simplified) {
                key=candidate.simplified;
                result=dictionary.meaning(key);
            }
            if(result!=null) {
                matched=i;
                hit=new Hit(key.text,result,title);
                return;
            }
        }
    }

    Hit lookup(Context c,File dir,List<? extends Dictionary> items) throws IOException {
        boolean damaged=false;
        for(Dictionary dict:items) {
            if(matched==keys.size()) break;
            if(!dict.enabled()) continue;
            try(RandomAccessFile input=new RandomAccessFile(new File(dir,dict.id()),"r")) {
                search(dict.name(),new Index(input),false);
            } catch(IOException e) { damaged=true; }
        }
        if(matched<keys.size()) {
            try {
                ByteBuffer data=builtin(c);
                search("CC-CEDICT · 中英词条",key->entry(data,key.raw),true);
            } catch(IOException e) {
                // An inaccessible fallback must not discard a working imported match.
                if(hit==null) throw new IOException("无法加载内置词典，请检查存储空间",e);
            }
        }
        if(hit==null && damaged) throw new IOException("词典文件无法读取，请重新导入");
        return hit;
    }

    // Only map the sorted tail (at most 8 MB). Read individual definitions on demand.
    private static final class Index implements Lookup {
        final RandomAccessFile f;
        final int start,count;
        final ByteBuffer offsets;
        Index(RandomAccessFile file) throws IOException {
            f=file;
            if(f.readInt()!=0x4b4c4431) throw new IOException();
            start=Integer.reverseBytes(f.readInt());
            count=Integer.reverseBytes(f.readInt());
            if(start<12 || start>512*1024*1024 || count<1 || count>500000 ||
                    f.length()!=start+16L*count) throw new IOException();
            offsets=f.getChannel().map(FileChannel.MapMode.READ_ONLY,start,16L*count)
                    .order(ByteOrder.LITTLE_ENDIAN);
        }
        private long hash(int i) { return offsets.getLong(16*i); }
        @Override public String meaning(Key key) throws IOException {
            int lo=0,hi=count;
            while(lo<hi) {
                int mid=(lo+hi)>>>1;
                if(Long.compareUnsigned(hash(mid),key.hash)<0) lo=mid+1;
                else hi=mid;
            }
            StringBuilder out=new StringBuilder();
            int used=0;
            for(int i=lo;i<count && hash(i)==key.hash;i++) {
                int at=offsets.getInt(16*i+8),len=offsets.getInt(16*i+12);
                if(at<12 || at>=start || len<3 || len>3881 || len>start-at) throw new IOException();
                int n=key.raw.length;
                if(len<=n+1) continue;
                f.seek(at);
                byte[] row=new byte[len];
                f.readFully(row);
                int prefix=0;
                while(prefix<n && row[prefix]==key.raw[prefix]) prefix++;
                if(prefix!=n || row[n]!='\t') continue;
                int size=len-n-1;
                if(used+size+(used>0?1:0)>3800) break;
                String definition=UTF_8.newDecoder().decode(ByteBuffer.wrap(row,n+1,size)).toString();
                if(definition.indexOf(0)>=0) throw new IOException();
                if(used>0) {out.append('\n');used++;}
                used+=size;
                out.append(definition);
            }
            return used==0?null:out.toString();
        }
    }

    private static ByteBuffer tsv;
    private static synchronized ByteBuffer builtin(Context c) throws IOException {
        if(tsv!=null) return tsv;
        File dir=c.getCacheDir();
        File target=new File(dir,"cedict-20261204.tsv");
        if(target.length()!=8543314) {
            File tmp=File.createTempFile("cedict-",".part",dir);
            try {
                try(InputStream in=new GZIPInputStream(c.getAssets().open("lexicon/cedict.tsv.gz"));
                    OutputStream out=new FileOutputStream(tmp)) {
                    byte[] buf=new byte[65536];
                    for(int n;(n=in.read(buf))!=-1;) out.write(buf,0,n);
                }
                if(tmp.length()!=8543314) throw new IOException("内置词典不完整");
                Files.move(tmp.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            } finally { tmp.delete(); }
        }
        try(FileInputStream in=new FileInputStream(target)) {
            return tsv=in.getChannel().map(FileChannel.MapMode.READ_ONLY,0,in.getChannel().size());
        }
    }

    private static String entry(ByteBuffer data,byte[] key) {
        int lo=0,hi=data.limit();
        while(lo<hi) {
            int a=(lo+hi)>>>1;
            while(a>lo && data.get(a-1)!='\n') a--;
            int tab=a;
            while(tab<hi && data.get(tab)!='\t' && data.get(tab)!='\n') tab++;
            if(tab==hi || data.get(tab)!='\t') return null;
            int cmp=0;
            for(int i=0;i<Math.min(key.length,tab-a) && cmp==0;i++) cmp=(key[i]&255)-(data.get(a+i)&255);
            if(cmp==0) cmp=key.length-(tab-a);
            if(cmp<0) {hi=a;continue;}
            int end=tab+1;
            while(end<hi && data.get(end)!='\n') end++;
            if(cmp>0) {lo=end+1;continue;}
            byte[] meaning=new byte[end-tab-1];
            ByteBuffer copy=data.duplicate();
            copy.position(tab+1);
            copy.get(meaning);
            return new String(meaning,UTF_8);
        }
        return null;
    }
}
