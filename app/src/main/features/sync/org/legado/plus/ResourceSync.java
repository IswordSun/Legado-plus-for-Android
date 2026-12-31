// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Independent, additive catalogs. Books, reading settings and vocabulary are never part of a resource. */
final class ResourceSync {
    static final int INDEX_BYTES=256*1024, LIMIT=256;
    static final ExecutorService IO=Executors.newSingleThreadExecutor();
    private static final AtomicBoolean queued=new AtomicBoolean();
    enum Kind {
        FONT("fonts","字体",LocalFonts.LIMIT),
        DICTIONARY("dictionaries","词典",DictionaryImport.MAX_FILE+16L*500000);
        final String key,title,domain;
        final long limit;
        Kind(String key,String title,long limit) {
            this.key=key; this.title=title; this.limit=limit;
            domain="reading_"+key+"_v1";
        }
        boolean enabled(DavAccount a) { return this==FONT?a.fonts:a.dictionaries; }
    }
    record Item(Kind kind,String id,String name,String format,long bytes,boolean installed) {
        String filename() { return id+"."+format; }
        JSONObject json() throws JSONException {
            return new JSONObject().put("name",name).put("format",format).put("bytes",bytes);
        }
        boolean valid() {
            return id.matches("[0-9a-f]{64}") && !name.trim().isEmpty() && name.getBytes(UTF_8).length<=120
                && !name.codePoints().anyMatch(Character::isISOControl) && UTF_8.newEncoder().canEncode(name)
                && bytes>=12 && bytes<=kind.limit
                && (kind==Kind.FONT?format.matches("ttf|ttc|otf"):format.equals("kld"));
        }
    }
    private record Source(Item item,File file) {}
    private final Context app;
    private final DavAccount account;
    private final Dav dav;
    private boolean background;
    ResourceSync(Context c,DavAccount a) throws Exception {
        if(a.id.isEmpty()) throw new Dav.Problem("请先设置 WebDAV");
        app=c.getApplicationContext();
        account=a;
        dav=new Dav(a);
    }
    static boolean index(String path) {
        for(Kind k:Kind.values()) if(path.equals(Dav.ROOT+k.domain+".json") || path.equals(DavLayout.path(k.domain))) return true;
        return false;
    }
    private void check(Kind k) throws Dav.Problem {
        DavAccount current=DavAccount.get(app);
        if(!k.enabled(account) || !k.enabled(current) || !current.id.equals(account.id) || (background && !current.auto))
            throw new Dav.Problem("同步设置已更改，请刷新");
    }
    // These are immutable app-private generations, never user paths. Cache their
    // digests so a routine shelf pass does not re-read a large dictionary.
    private Map<String,Source> local(Kind k) throws Exception {
        Map<String,Source> result=new LinkedHashMap<>();
        SharedPreferences cache=app.getSharedPreferences("resource-digests-"+k.key,0);
        Map<String,String> fresh=new HashMap<>();
        if(k==Kind.FONT) {
            for(int id:LocalFonts.ids(app)) if(id>=ReadingStyle.FONTS.length)
                add(result,cache,fresh,k,LocalFonts.name(app,id),LocalFonts.file(app,id));
        } else {
            Words words=new Words(app);
            for(Words.Dict dict:words.catalog().items()) add(result,cache,fresh,k,dict.name(),words.dictionary(dict));
        }
        if(!fresh.equals(cache.getAll())) {
            SharedPreferences.Editor update=cache.edit().clear();
            fresh.forEach(update::putString);
            update.apply();
        }
        return result;
    }
    private static void add(Map<String,Source> result,SharedPreferences cache,Map<String,String> fresh,
                            Kind k,String title,File file) throws Exception {
        long size=file.length();
        if(!file.isFile() || size<12 || size>k.limit) return;
        String key=file.getName()+":"+size+":"+file.lastModified();
        String id=cache.getString(key,null);
        String ext="kld";
        if(k==Kind.FONT) try(DataInputStream in=new DataInputStream(new FileInputStream(file))) {
            ext=switch(in.readInt()) {
                case 0x74746366 -> "ttc";
                case 0x4f54544f -> "otf";
                case 0x00010000,0x74727565 -> "ttf";
                default -> "";
            };
            if(ext.isEmpty()) return;
        }
        if(id==null) {
            MessageDigest sha=MessageDigest.getInstance("SHA-256");
            try(InputStream in=new FileInputStream(file)) {
                byte[] buffer=new byte[65536];
                for(int n;(n=in.read(buffer))!=-1;) sha.update(buffer,0,n);
            }
            id=Wire.hex(sha.digest());
        }
        String name=title.trim();
        while(name.getBytes(UTF_8).length>120) name=name.substring(0,name.offsetByCodePoints(name.length(),-1));
        Item item=new Item(k,id,name,ext,size,true);
        if(!item.valid()) return;
        fresh.put(key,id);
        result.putIfAbsent(id,new Source(item,file));
    }

    private static Map<String,Item> parse(Kind k,JSONObject doc,Map<String,Source> local) throws Exception {
        Map<String,Item> items=new LinkedHashMap<>();
        if(doc==null) return items;
        if(doc.length()!=2 || !Integer.valueOf(1).equals(doc.opt("version"))) throw new JSONException("resource version");
        JSONObject rows=doc.getJSONObject("items");
        if(rows.length()>LIMIT) throw new JSONException("resource count");
        for(Iterator<String> it=rows.keys();it.hasNext();) {
            String id=it.next();
            JSONObject row=rows.getJSONObject(id);
            if(row.length()!=3 || !(row.get("name") instanceof String) || !(row.get("format") instanceof String)
                    || !(row.get("bytes") instanceof Integer || row.get("bytes") instanceof Long))
                throw new JSONException("resource fields");
            Item item=new Item(k,id,row.getString("name"),row.getString("format"),row.getLong("bytes"),local.containsKey(id));
            if(!item.valid() || (item.installed() && local.get(id).item().bytes()!=item.bytes()))
                throw new JSONException("resource");
            items.put(id,item);
        }
        return items;
    }

    private void publish(Kind k) throws Exception {
        check(k);
        Map<String,Source> local=local(k);
        Set<String> sent=new HashSet<>();
        dav.sync(k.domain,"{\"version\":1,\"items\":{}}",doc->{
            check(k);
            Map<String,Item> cloud=parse(k,doc,local);
            JSONObject rows=doc.getJSONObject("items");
            for(Source source:local.values()) {
                Item item=source.item();
                if(cloud.containsKey(item.id())) continue;
                if(rows.length()>=LIMIT) throw new Dav.Problem("云端"+k.title+"已达到 256 项上限");
                check(k);
                if(sent.add(item.id())) dav.publishResource(item,source.file());
                rows.put(item.id(),item.json());
            }
            check(k);
            return rows.length()!=cloud.size();
        },legacy->{
            for(Item item:parse(k,legacy,local).values()) {
                check(k);
                Source source=local.get(item.id());
                if(source!=null) dav.publishResource(item,source.file());
                else dav.copyResource(item);
            }
        });
    }

    static CompletableFuture<String> sync(Context c,DavAccount a,boolean manual) {
        if(a.id.isEmpty() || !(a.fonts || a.dictionaries) || (!manual && !queued.compareAndSet(false,true)))
            return CompletableFuture.completedFuture("");
        return CompletableFuture.supplyAsync(()->{
            try {
                ResourceSync job=new ResourceSync(c,a);
                job.background=!manual;
                StringJoiner problems=new StringJoiner("；");
                for(Kind k:Kind.values()) if(k.enabled(a)) {
                    try { job.publish(k); }
                    catch(Exception e) { problems.add(k.title+"未同步 · "+Sync.failure(e)); }
                }
                return problems.toString();
            } catch(Exception e) {
                return "阅读资源未同步 · "+Sync.failure(e);
            } finally {
                if(!manual) queued.set(false);
            }
        },IO);
    }

    List<Item> list(Kind k) throws Exception {
        check(k);
        Map<String,Source> local=local(k);
        List<Item> items=new ArrayList<>(parse(k,dav.read(k.domain),local).values());
        check(k);
        items.sort(Comparator.comparing(Item::name).thenComparing(Item::id));
        return items;
    }
    void download(Kind k,String id) throws Exception {
        check(k);
        Map<String,Source> local=local(k);
        Item item=parse(k,dav.read(k.domain),local).get(id);
        if(item==null) throw new Dav.Problem("文件已变更，请刷新");
        if(item.installed()) return;
        if(k==Kind.DICTIONARY && new Words(app).catalog().items().size()>=16)
            throw new Dav.Problem("已达到 16 本词典上限，请先移除一本");
        File parent=new File(app.getCacheDir(),"reading-resources");
        if(!parent.isDirectory() && !parent.mkdir()) throw new IOException("无法创建下载目录");
        // Only one download runs on IO. Reclaim files left by a process stop.
        File[] stale=parent.listFiles((dir,name)->name.startsWith("reading-resource-") && name.endsWith(".part"));
        if(stale!=null) for(File part:stale) part.delete();
        if(parent.getUsableSpace()<item.bytes()*(k==Kind.FONT?2:1)+(8L<<20))
            throw new Dav.Problem("存储空间不足，请清理后再试");
        String title=item.name().replaceAll("\\p{Cf}","").trim();
        if(title.isEmpty()) throw new Dav.Problem("云端文件名无效");
        for(Source source:local.values()) if(source.item().name().equals(title)) {
            title+=" · "+id.substring(0,8);
            break;
        }
        File tmp=File.createTempFile("reading-resource-",".part",parent);
        try {
            check(k);
            dav.downloadResource(item,tmp);
            check(k);
            if(k==Kind.FONT) {
                try(InputStream in=new FileInputStream(tmp)) {
                    LocalFonts.install(app,title+"."+item.format(),in);
                } catch(IOException invalid) { throw new Dav.Problem("字体无法安装，请检查字体文件"); }
            } else {
                try { new Words(app).install(new DictionaryImport(tmp,title,id),null); }
                catch(IOException invalid) { throw new Dav.Problem("词典无法安装，请检查词典文件及剩余空间"); }
            }
        } finally { tmp.delete(); }
    }
}
