// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.util.AtomicFile;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.*;
import java.util.*;
import org.json.*;
import org.legado.plus.GroupData.Change;
import static java.nio.charset.StandardCharsets.UTF_8;

/** One immutable, account-scoped snapshot is shared by the manager and the DAV worker.
 * Only file operations are serialized. No account lock is held across network calls. */
final class Sources {
    static final class Item {
        final String url,name,group,version;
        final boolean enabled,publicReading;
        final WebSource web;
        // null: no sign-in, empty: form, otherwise the expected web authorization host.
        final String loginHost;
        Item(String url,String name,String group,boolean enabled,String loginHost,String version,WebSource web,
             boolean publicReading) {
            this.publicReading=publicReading;
            this.web=web;
            this.url=url; this.name=name; this.group=group; this.enabled=enabled;
            this.loginHost=loginHost;
            this.version=version;
        }
        boolean matches(String lower) {
            return lower.isEmpty() || name.toLowerCase(Locale.ROOT).contains(lower)
                    || url.toLowerCase(Locale.ROOT).contains(lower)
                    || group.toLowerCase(Locale.ROOT).contains(lower);
        }
    }
    static final class Preview {
        final int added,updated,unchanged;
        final Set<String> services=new LinkedHashSet<>();
        final List<Item> items;
        private final Sources owner;
        private Map<String,Integer> reviews=Collections.emptyMap();
        Preview withReviews(Context app) {
            reviews=SourceReviews.collect(app,changes.values());
            return this;
        }
        int reviewFlags(Item item, Map<String,Integer> saved) {
            return (changes.containsKey(item.url)?reviews:saved).getOrDefault(item.url,0);
        }
        private final Map<String,SourceRule> changes=new LinkedHashMap<>();
        Preview(Sources owner,Map<String,SourceRule> imported) throws Exception {
            this.owner=owner;
            int count=0;
            List<Item> rows=new ArrayList<>();
            boolean attaching=imported.values().iterator().next().companion;
            if(attaching && imported.size()>64) throw invalid();
            for(SourceRule rule:imported.values()) {
                if(rule.companion!=attaching) throw invalid();
                SourceRule old=owner.rules.get(rule.item.url);
                if(attaching) {
                    if(old==null) continue;
                    rule=old.attach(owner.app,rule,services);
                } else if(rule.publicReading) {
                    rule.readingJson(owner.app);
                }
                if(old!=null && old.version.equals(rule.version)) {
                    rows.add(old.item);
                    continue;
                }
                if(old==null) count++;
                // Never trust an imported filename. Keep the same key for books
                // already on a shelf, including a deleted and later restored source.
                String file=old==null?owner.retired.get(rule.key):old.binding();
                if(file==null) file=SourceRule.filename(rule.item.name,rule.item.url);
                boolean enabled=old==null?rule.item.enabled:old.item.enabled;
                SourceRule normalized=rule.change("kindleSourceFile",file,"enabled",String.valueOf(enabled));
                changes.put(rule.item.url,normalized);
                rows.add(normalized.item);
            }
            if(attaching && rows.isEmpty()) throw new Dav.Problem("请先导入与公开阅读配置匹配的原书源");
            added=count;
            updated=changes.size()-count;
            unchanged=rows.size()-changes.size();
            items=Collections.unmodifiableList(rows);
        }
    }

    private static Sources cached;
    // One immutable snapshot per account and revision. No UI binding launches
    // the parser, and the picker shares the manager's result.
    private Map<String,Integer> reviews;
    synchronized Map<String,Integer> reviews(Context app) {
        if(reviews==null) reviews=SourceReviews.collect(app,rules.values());
        return reviews;
    }
    private final String account,storage;
    final Map<String,SourceRule> rules=new TreeMap<>();
    final Map<String,String> baseline=new TreeMap<>(),retired=new TreeMap<>();
    final Map<String,Change<Boolean>> edits=new TreeMap<>();
    private final Context app;
    private Sources(Context c,String account,String storage) {
        this.app=c.getApplicationContext();
        this.account=account;
        this.storage=storage;
    }
    private Sources(Sources previous,String storage) {
        this(previous.app,previous.account,storage);
        rules.putAll(previous.rules);
        baseline.putAll(previous.baseline);
        edits.putAll(previous.edits);
        retired.putAll(previous.retired);
    }
    static synchronized Sources load(Context context) throws Dav.Problem {
        String id=DavAccount.get(context).id;
        if(cached!=null && cached.account.equals(id)) return cached;
        try {
            AtomicFile pending=file(context,id+"-pending");
            if(!id.isEmpty() && pending.getBaseFile().isFile()) {
                Sources merged=read(context,id,id);
                merged.adopt(read(context,id,id+"-pending"));
                merged.save(context);
                pending.delete();
                return merged;
            }
            String storage=(!file(context,id).getBaseFile().isFile() && file(context,"").getBaseFile().isFile())?"":id;
            return cached=read(context,id,storage);
        } catch(Exception e) {
            throw new Dav.Problem("本机书源读取失败，已保留原文件");
        }
    }
    List<Item> items() {
        List<Item> list=new ArrayList<>(rules.size());
        for(SourceRule rule:rules.values()) list.add(rule.item);
        list.sort((a,b)->a.name.compareToIgnoreCase(b.name));
        return list;
    }
    private SourceRule get(String url) throws Dav.Problem {
        SourceRule existing=rules.get(url);
        if(existing==null) throw new Dav.Problem("书源已移除，请重新选择");
        return existing;
    }
    String read(String url) throws Dav.Problem { return get(url).json(); }
    SourceRule.Selector selector(String url,SourceRule.Field field) throws Exception {
        return get(url).new Selector(field);
    }
    void editSelector(Context c,String url,SourceRule.Field field,String value) throws Exception {
        SourceRule updated=selector(url,field).update(value);
        if(updated==get(url)) return;
        Sources next=new Sources(this,storage);
        next.rules.put(url,updated);
        commit(c,next);
    }
    Preview preview(String json) throws Exception {
        if(json==null || json.length()>ShelfDocument.LIMIT) throw tooLarge();
        if(!UTF_8.newEncoder().canEncode(json)) throw invalid();
        byte[] utf8=json.getBytes(UTF_8);
        return preview(utf8,utf8.length);
    }
    Preview preview(InputStream input) throws Exception {
        class Buffer extends ByteArrayOutputStream {
            Preview finish() throws Exception { return preview(buf,count); }
        }
        Buffer buffer=new Buffer();
        byte[] chunk=new byte[16384];
        for(int n;(n=input.read(chunk))!=-1;) {
            if(buffer.size()+n>ShelfDocument.LIMIT) throw tooLarge();
            buffer.write(chunk,0,n);
        }
        return buffer.finish();
    }
    private Preview preview(byte[] utf8,int length) throws Exception {
        if(length>ShelfDocument.LIMIT) throw tooLarge();
        try {
            Map<String,SourceRule> rows=SourceRule.parse(utf8,0,length,false);
            if(rows.isEmpty()) throw new Dav.Problem("没有找到书源");
            return new Preview(this,rows);
        } catch(JSONException e) { throw invalid(); }
    }
    private static Dav.Problem invalid() { return new Dav.Problem("书源格式有误，请检查 JSON、名称、网址和规则字段"); }
    private static Dav.Problem tooLarge() { return new Dav.Problem("书源数据超过 16 MiB 上限，已保留原记录"); }
    private static Dav.Problem stale() { return new Dav.Problem("书源已更新，请重新选择"); }
    private void membership(String key,boolean removed) throws Dav.Problem {
        Change<Boolean> old=edits.get(key);
        if(removed==(old!=null && old.value)) return;
        if(old!=null && old.revision>=Long.MAX_VALUE-1) throw new Dav.Problem("书源版本号超出范围");
        edits.put(key,new Change<>(old==null?1:old.revision+1,removed));
    }
    void apply(Context c,Preview preview) throws Exception {
        if(preview.owner!=this) throw stale();
        if(preview.changes.isEmpty()) return;
        Sources next=new Sources(this,storage);
        for(SourceRule rule:preview.changes.values()) {
            next.membership(rule.key,false);
            next.retired.remove(rule.key);
            next.rules.put(rule.item.url,rule);
        }
        commit(c,next);
    }
    void edit(Context c,String url,String json) throws Exception {
        get(url);
        Preview preview=preview(json);
        if(preview.items.size()!=1 || !url.equals(preview.items.get(0).url))
            throw new Dav.Problem("编辑时请保留原书源网址，新增书源请使用导入");
        apply(c,preview);
    }
    void rename(Context c,String url,String name,String group) throws Exception {
        String title=GroupData.trim(name);
        if(title.isEmpty()) throw new Dav.Problem("请填写书源名称");
        Sources next=new Sources(this,storage);
        next.rules.put(url,get(url).change("bookSourceName",title,"bookSourceGroup",GroupData.trim(group)));
        commit(c,next);
    }
    void assign(Context c,Collection<String> urls,String group) throws Exception {
        Sources next=new Sources(this,storage);
        String label=GroupData.trim(group);
        int bytes=SourceRule.body(rules).length;
        for(String url:new LinkedHashSet<>(urls)) if(!get(url).item.group.equals(label)) {
            SourceRule revised=get(url).change("bookSourceGroup",label);
            bytes+=revised.size()-get(url).size();
            if(bytes>ShelfDocument.LIMIT) throw tooLarge();
            next.rules.put(url,revised);
        }
        commit(c,next);
    }
    void setEnabled(Context c,Collection<String> urls,boolean enabled) throws Exception {
        Sources next=new Sources(this,storage);
        for(String url:urls) if(get(url).item.enabled!=enabled)
            next.rules.put(url,get(url).change("enabled",String.valueOf(enabled)));
        commit(c,next);
    }
    void delete(Context c,Collection<String> urls) throws Exception {
        Sources next=new Sources(this,storage);
        for(String url:urls) {
            SourceRule rule=get(url);
            // Removing a never-linked rule must not delete a stranger's copy
            // when the user later connects this phone to a WebDAV account.
            if(!storage.isEmpty()) {
                next.membership(rule.key,true);
                next.retired.put(rule.key,rule.binding());
            }
            next.rules.remove(url);
        }
        commit(c,next);
    }
    private boolean sameContent(Sources current) {
        if(!rules.keySet().equals(current.rules.keySet())) return false;
        for(SourceRule rule:rules.values()) {
            SourceRule now=current.rules.get(rule.item.url);
            if(!version(rule).equals(version(now)) || !rule.file.equals(now.file)) return false;
        }
        return true;
    }
    private void commit(Context c,Sources next) throws Exception {
        synchronized(Sources.class) {
            Sources current=load(c);
            if(this!=current) {
                // Background sync may have acknowledged the exact version shown
                // while a user was editing it. Preserve the newer baseline.
                if(!account.equals(current.account) || !sameContent(current)) throw stale();
                Sources refreshed=new Sources(current,current.storage);
                for(SourceRule rule:rules.values()) if(!next.rules.containsKey(rule.item.url)) {
                    refreshed.rules.remove(rule.item.url);
                    if(!current.storage.isEmpty()) {
                        refreshed.membership(rule.key,true);
                        refreshed.retired.put(rule.key,rule.binding());
                    }
                }
                for(SourceRule rule:next.rules.values()) if(rules.get(rule.item.url)!=rule) {
                    if(!rules.containsKey(rule.item.url) && current.edits.get(rule.key)!=edits.get(rule.key))
                        throw stale();
                    refreshed.membership(rule.key,false);
                    refreshed.retired.remove(rule.key);
                    refreshed.rules.put(rule.item.url,rule);
                }
                next=refreshed;
            }
            if(next.rules.equals(current.rules)) return;
            next.save(c);
        }
        if(DavAccount.get(c).sources) Sync.request(c);
    }

    // Before first verified sync, edits made with no account remain on the device.
    // A failed login must not permanently claim those edits for the wrong account.
    private void adopt(Sources offline) {
        for(SourceRule rule:offline.rules.values()) rules.putIfAbsent(rule.item.url,rule);
        // No unbound deletions or retired filenames cross the account boundary.
    }
    static synchronized Sources snapshot(Context c,String id) throws Exception {
        Sources current=load(c);
        if(!current.account.equals(id)) throw stale();
        if(!current.storage.isEmpty() && file(c,"").getBaseFile().isFile()) {
            Sources combined=new Sources(current,id);
            combined.adopt(read(c,id,""));
            return combined;
        }
        return current;
    }
    static synchronized void accept(Context c,Sources old,Map<String,SourceRule> received,
                                    Map<String,Change<Boolean>> published) throws Exception {
        Sources current=load(c);
        if(old!=current && (!old.account.equals(current.account) || !old.sameContent(snapshot(c,old.account))))
            throw new Dav.Problem("同步期间书源已修改，本机修改将在下次同步时合并");
        Sources next=new Sources(old,old.account);
        next.edits.putAll(published);
        for(SourceRule rule:old.rules.values()) if(!received.containsKey(rule.item.url))
            next.retired.put(rule.key,rule.binding());
        next.rules.clear();
        next.baseline.clear();
        boolean changed=old.rules.size()!=received.size();
        for(SourceRule rule:received.values()) {
            SourceRule previous=old.rules.get(rule.item.url);
            next.rules.put(rule.item.url,rule);
            next.baseline.put(rule.key,version(rule));
            next.retired.remove(rule.key);
            if(previous==null || !previous.file.equals(rule.file) || !version(previous).equals(version(rule))) changed=true;
        }
        File offline=file(c,"").getBaseFile();
        if(offline.isFile()) {
            AtomicFile pending=file(c,old.account+"-pending");
            Files.move(offline.toPath(),pending.getBaseFile().toPath(),StandardCopyOption.ATOMIC_MOVE);
            cached=null;
            next.save(c);
            pending.delete();
        } else if(changed || !old.baseline.equals(next.baseline) || !old.edits.equals(next.edits)) next.save(c);
    }
    static String version(SourceRule rule) { return rule.version+(rule.item.enabled?"1":"0"); }

    private static AtomicFile file(Context c,String id) {
        return new AtomicFile(new File(c.getNoBackupFilesDir(),"sources-"+(id.isEmpty()?"offline":id)+".bin"));
    }
    private static final int MAGIC=0x53524331;
    private static final int META_LIMIT=12*1024*1024;
    private static byte[] block(DataInputStream in,int limit) throws IOException {
        int n=in.readInt();
        if(n<=0 || n>limit) throw new IOException("invalid block");
        byte[] raw=new byte[n];
        in.readFully(raw);
        return raw;
    }
    private static Sources read(Context c,String account,String id) throws Exception {
        AtomicFile file=file(c,id);
        Sources state=new Sources(c,account,id);
        try(FileInputStream raw=file.openRead()) {
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            DataInputStream in=new DataInputStream(new DigestInputStream(raw,digest));
            if(in.readInt()!=MAGIC) throw new IOException("unknown source format");
            byte[] metadata=block(in,META_LIMIT),body=block(in,ShelfDocument.LIMIT);
            byte[] checksum=new byte[32];
            new DataInputStream(raw).readFully(checksum);
            if(raw.read()!=-1 || !MessageDigest.isEqual(checksum,digest.digest())) throw new IOException("incomplete source data");
            JSONObject meta=new JSONObject(new String(metadata,UTF_8));
            if(!id.equals(meta.getString("account")) && !(id.endsWith("-pending") && meta.getString("account").isEmpty()))
                throw new IOException("wrong source account");
            JSONObject baseline=meta.getJSONObject("baseline"),retired=meta.getJSONObject("retired");
            for(Iterator<String> i=baseline.keys();i.hasNext();) { String key=i.next(); state.baseline.put(key,baseline.getString(key)); }
            for(Iterator<String> i=retired.keys();i.hasNext();) { String key=i.next(); state.retired.put(key,retired.getString(key)); }
            state.edits.putAll(SourceSync.changes(meta.getJSONObject("edits").toString()));
            state.rules.putAll(SourceRule.parse(body,0,body.length,true));
            return state;
        } catch(FileNotFoundException e) {
            if(file.getBaseFile().exists()) throw e;
            return state;
        }
    }
    private void save(Context c) throws Exception {
        Dav.Body body=SourceRule.body(rules);
        if(body.length>ShelfDocument.LIMIT) throw tooLarge();
        JSONObject ledger=SourceSync.ledger(edits);
        byte[] metadata=new JSONObject().put("account",storage).put("baseline",new JSONObject(baseline))
            .put("retired",new JSONObject(retired)).put("edits",ledger).toString().getBytes(UTF_8);
        if(metadata.length>META_LIMIT || ledger.toString().getBytes(UTF_8).length>ShelfDocument.LOCAL_LIMIT)
            throw new Dav.Problem("书源变更记录超出容量，已保留原记录");
        AtomicFile target=file(c,storage);
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        FileOutputStream raw=target.startWrite();
        byte[] checksum;
        try {
            DataOutputStream out=new DataOutputStream(new BufferedOutputStream(new DigestOutputStream(raw,digest)));
            out.writeInt(MAGIC);
            out.writeInt(metadata.length); out.write(metadata);
            out.writeInt(body.length); body.writer.write(out);
            out.flush();
            checksum=digest.digest();
            raw.write(checksum);
            target.finishWrite(raw);
        } catch(IOException e) {
            target.failWrite(raw);
            throw e;
        }
        // Verify the file actually installed by AtomicFile before advancing the cache.
        try(RandomAccessFile saved=new RandomAccessFile(target.getBaseFile(),"r")) {
            byte[] tail=new byte[32];
            saved.seek(saved.length()-tail.length);
            saved.readFully(tail);
            if(!MessageDigest.isEqual(checksum,tail)) throw new IOException("source replacement failed");
        }
        cached=this;
        SourceSessions.prune(c,account,rules.values());
    }
}
