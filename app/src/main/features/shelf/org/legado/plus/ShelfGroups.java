// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.util.AtomicFile;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.legado.plus.Books.Book;
import static java.nio.charset.StandardCharsets.UTF_8;

/** One immutable view per shelf refresh. Network I/O never holds the local edit lock. */
final class ShelfGroups {
    static final class Group {
        final String id,name;
        final boolean pinned;
        Group(String id,String name,boolean pinned) { this.id=id; this.name=name; this.pinned=pinned; }
    }
    final String error;
    private final GroupData data;
    private final String account,storage;
    private final List<Group> groups;
    private final Map<String,String> keys=new ConcurrentHashMap<>();
    private static volatile ShelfGroups cached;

    private ShelfGroups(String account,String storage,GroupData data,String error) {
        this.storage=storage;
        this.account=account;
        this.data=data;
        this.error=error;
        List<Group> active=new ArrayList<>();
        for(String id:data.groups.keySet()) if(data.active(id))
            active.add(new Group(id,data.groups.get(id).value,data.pinned(id)));
        active.sort((a,b)->GroupData.compareNames(a.name,b.name)); // Stable ID order for matching names.
        groups=Collections.unmodifiableList(active);
    }
    List<Group> groups() { return groups; }
    private String key(Book book) {
        return keys.computeIfAbsent(book.groupIdentity==null?book.id:book.groupIdentity,id->(book.cloud || book.kindle)?
                CloudShelf.id(id):GroupData.PRIVATE+Wire.bindingId("android-local",id));
    }
    boolean contains(String group,Book book) { return data.contains(group,key(book)); }
    boolean pinned(Book book) { return !data.pins.isEmpty() && data.pinned(key(book)); }

    private static AtomicFile file(Context c,String account) {
        return new AtomicFile(new File(c.getNoBackupFilesDir(),"groups-"+(account.isEmpty()?"offline":account)+".json"));
    }
    private static GroupData read(Context c,String account) throws Exception {
        AtomicFile source=file(c,account);
        try(FileInputStream input=source.openRead()) {
            long size=input.getChannel().size();
            if(size<=0 || size>ShelfDocument.LOCAL_LIMIT) throw new IOException();
            byte[] bytes=new byte[(int)size];
            new DataInputStream(input).readFully(bytes);
            String raw=UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            return ShelfDocument.parse(raw,true).data;
        } catch(FileNotFoundException absent) {
            if(source.getBaseFile().exists()) throw absent;
            return new GroupData();
        }
    }
    static ShelfGroups load(Context c) {
        String id=DavAccount.get(c).id;
        ShelfGroups state=cached;
        if(state!=null && id.equals(state.account)) return state;
        synchronized(ShelfGroups.class) {
            try { return current(c,id); }
            catch(Exception bad) { return new ShelfGroups(id,id,new GroupData(),"本机分组读取失败，已保留原记录"); }
        }
    }
    private static ShelfGroups current(Context c,String id) throws Exception {
        if(!id.equals(DavAccount.get(c).id)) throw new Dav.Problem("同步账号已更改");
        if(cached==null || !id.equals(cached.account)) {
            // A failed first connection must not bind offline folders to a mistyped URL.
            // If there is a verified handoff from an interrupted save, resume it first.
            String pending=id+"-pending";
            if(!id.isEmpty() && file(c,pending).getBaseFile().isFile()) {
                GroupData restored=read(c,id);
                restored.merge(read(c,pending),false);
                save(c,id,id,restored);
                file(c,pending).delete();
            } else {
                String storage=!file(c,id).getBaseFile().exists() && file(c,"").getBaseFile().isFile()?"":id;
                cached=new ShelfGroups(id,storage,read(c,storage),"");
            }
        }
        return cached;
    }
    private static void save(Context c,String account,String storage,GroupData next) throws Exception {
        byte[] bytes=ShelfDocument.encode(next).getBytes(UTF_8);
        AtomicFile target=file(c,storage);
        FileOutputStream out=target.startWrite();
        try {
            out.write(bytes);
            target.finishWrite(out);
        } catch(IOException e) {
            target.failWrite(out);
            throw e;
        }
        // AtomicFile.finishWrite can report a failed replacement only to logcat.
        if(!Arrays.equals(bytes,target.readFully())) throw new IOException("group storage");
        cached=new ShelfGroups(account,storage,next,"");
    }

    String edit(Context c,String action,String group,String name,boolean enabled,List<Book> selection) throws Exception {
        if(!error.isEmpty()) throw new Dav.Problem(error);
        String result;
        try {
            synchronized(ShelfGroups.class) {
                if(current(c,account)!=this) throw new Dav.Problem("书架已更新，请重新选择");
                Set<String> books=new LinkedHashSet<>();
                if(selection!=null && !selection.isEmpty()) {
                    Set<String> visible=new HashSet<>();
                    for(Book book:CloudShelf.visible(c,new Books(c).list())) visible.add(book.id);
                    for(Book book:selection) {
                        if(book==null || !visible.contains(book.id)) throw new Dav.Problem("书籍已移出，请重新选择");
                        books.add(key(book));
                    }
                }
                GroupData next=new GroupData();
                next.merge(data,false);
                result=next.edit(action,group,name,enabled,books);
                save(c,account,storage,next);
            }
        } catch(Dav.Problem|IllegalArgumentException e) { throw e; }
        catch(Exception e) { throw new Dav.Problem("分组保存失败，请检查存储空间"); }
        if(DavAccount.get(c).groups) Sync.request(c);
        return result;
    }

    static synchronized void forget(Context c,String account,Set<String> ids) throws Exception {
        ShelfGroups before=current(c,account);
        GroupData next=new GroupData();
        next.merge(before.data,false);
        if(next.forget(ids)) save(c,account,before.storage,next);
    }

    static int exchange(Context c,DavAccount a,Dav dav) throws Exception {
        GroupData local=null;
        if(a.groups) synchronized(ShelfGroups.class) {
            ShelfGroups view=current(c,a.id);
            local=view.data;
            if(!view.storage.isEmpty() && file(c,"").getBaseFile().isFile()) {
                // A previously used account may have its own local history.
                GroupData combined=read(c,"");
                combined.merge(local,false);
                local=combined;
            }
        }
        SourceSync sources=a.sources?new SourceSync(c,a,dav):null;
        GroupData merged=dav.organization(local,sources);
        if(a.groups) synchronized(ShelfGroups.class) {
            // An edit can finish while HTTP is in flight. Keep both snapshots,
            // including device-only trial memberships omitted from the DAV document.
            GroupData next=new GroupData();
            next.merge(current(c,a.id).data,false);
            boolean changed=next.merge(local,false);
            changed|=next.merge(merged,false);
            File offline=file(c,"").getBaseFile();
            if(offline.isFile()) {
                // Claim only after successful exchange. A crash between this rename
                // and the verified save leaves a recoverable file for this account only.
                AtomicFile pending=file(c,a.id+"-pending");
                Files.move(offline.toPath(),pending.getBaseFile().toPath(),StandardCopyOption.ATOMIC_MOVE);
                cached=null;
                save(c,a.id,a.id,next);
                pending.delete();
            } else if(changed) save(c,a.id,a.id,next);
        }
        return sources==null?0:sources.finish(c);
    }
}
