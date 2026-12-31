// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteOpenHelper;
import android.net.Uri;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Local only. No reader positions, book files or account state are modified here. */
final class Words {
    record Dict(String id,String name,int count,boolean enabled) implements Lexicon.Dictionary {}
    record Catalog(List<Dict> items,boolean manual) {}
    record Imported(String name,int count,int skipped) {}
    record Card(String term,String meaning,String book,String example,int hits,boolean mastered,long revision) {}
    record Batch(List<Card> items,int total) {}
    static final class Exists extends IOException {
        final String id;
        Exists(String filename,String id) {
            super("已导入「"+filename+"」。覆盖后会保留已收录的生词。");
            this.id=id;
        }
    }

    private static final Object LOCK=new Object(), IMPORT=new Object();
    private static Store store;
    private final File dir;
    private final Context app;

    Words(Context context) {
        app=context.getApplicationContext();
        dir=new File(app.getNoBackupFilesDir(),"dictionaries");
    }

    private static final class Store extends SQLiteOpenHelper {
        Store(Context c) { super(c,"words.db",null,1); }
        @Override public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE dictionaries (id TEXT PRIMARY KEY,filename TEXT NOT NULL UNIQUE,"+
                    "name TEXT NOT NULL,entries INTEGER NOT NULL,enabled INTEGER NOT NULL,priority INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE options (manual INTEGER NOT NULL)");
            db.execSQL("INSERT INTO options VALUES (0)");
            // AUTOINCREMENT prevents a stale review dialog from changing a deleted and re-added word.
            db.execSQL("CREATE TABLE cards (revision INTEGER PRIMARY KEY AUTOINCREMENT,term TEXT UNIQUE NOT NULL,"+
                    "meaning TEXT NOT NULL,book TEXT NOT NULL,example TEXT NOT NULL,hits INTEGER NOT NULL,mastered INTEGER NOT NULL)");
            db.execSQL("CREATE INDEX review ON cards(mastered,revision DESC)");
        }
        @Override public void onUpgrade(SQLiteDatabase db,int from,int to) {
            throw new SQLiteException("Unsupported vocabulary version");
        }
    }

    private interface Task<T> { T run(SQLiteDatabase db) throws IOException; }
    private <T> T access(Task<T> task) throws IOException {
        synchronized(LOCK) {
            try {
                if(store==null) store=new Store(app);
                return task.run(store.getWritableDatabase());
            } catch(SQLiteException e) { throw new IOException("无法读写词典和生词本，请检查存储空间",e); }
        }
    }

    private static Catalog readCatalog(SQLiteDatabase db) throws IOException {
        List<Dict> items=new ArrayList<>();
        try(Cursor c=db.rawQuery("SELECT id,name,entries,enabled FROM dictionaries ORDER BY priority DESC",null)) {
            while(c.moveToNext()) {
                String id=c.getString(0);
                if(!id.matches("[0-9a-f]{32}")) throw new IOException("词典索引异常");
                items.add(new Dict(id,c.getString(1),c.getInt(2),c.getInt(3)!=0));
            }
        }
        return new Catalog(items,DatabaseUtils.longForQuery(db,"SELECT manual FROM options",null)!=0);
    }

    File dictionary(Dict dict) { return new File(dir,dict.id()); }

    Catalog catalog() throws IOException { return access(Words::readCatalog); }
    void manual(boolean manual) throws IOException {
        access(db->{db.execSQL("UPDATE options SET manual=?",new Object[]{manual?1:0});return null;});
    }

    private static long top(SQLiteDatabase db) {
        return DatabaseUtils.longForQuery(db,"SELECT COALESCE(MAX(priority),0)+1 FROM dictionaries",null);
    }

    void manage(String id,String op) throws IOException {
        access(db->{
            Dict item=readCatalog(db).items.stream().filter(d->d.id.equals(id)).findFirst()
                    .orElseThrow(()->new IOException("词典已变更，请刷新"));
            String[] key={id};
            if(op.equals("remove")) {
                db.delete("dictionaries","id=?",key);
                new File(dir,id).delete();
            } else {
                ContentValues values=new ContentValues();
                if(op.equals("prefer")) { values.put("priority",top(db)); values.put("enabled",1); }
                else if(op.equals("enable")) values.put("enabled",item.enabled?0:1);
                else throw new IOException("未知词典操作");
                db.update("dictionaries",values,"id=?",key);
            }
            return null;
        });
    }

    DictionaryImport selection(List<Uri> files) throws IOException {
        return new DictionaryImport(DictionaryImport.select(app,files));
    }

    private static String previous(SQLiteDatabase db,String filename) {
        try(Cursor c=db.rawQuery("SELECT id FROM dictionaries WHERE filename=?",new String[]{filename})) {
            return c.moveToFirst()?c.getString(0):null;
        }
    }

    Imported install(DictionaryImport job,String confirmed) throws IOException {
        String filename=job.filename();
        // Only publishers serialize. Lookups continue to use the old index throughout parsing.
        synchronized(IMPORT) {
            String before=access(db->{
                Catalog catalog=readCatalog(db);
                String old=previous(db,filename);
                if(old!=null && confirmed==null) throw new Exists(filename,old);
                if(!Objects.equals(confirmed,old)) throw new IOException("词典已变更，请重新选择文件");
                if(old==null && catalog.items.size()>=16) throw new IOException("最多可导入 16 本词典");
                // A stopped import can leave its scratch directory or an unreferenced generation.
                File[] files=dir.listFiles();
                if(files!=null) for(File f:files) {
                    String name=f.getName();
                    if(name.startsWith("stage-") || (name.matches("[0-9a-f]{32}") &&
                            catalog.items.stream().noneMatch(d->d.id.equals(name)))) Publication.delete(f);
                }
                return old;
            });
            if(!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建词典目录");
            File stage;
            try { stage=Files.createTempDirectory(dir.toPath(),"stage-").toFile(); }
            catch(IOException e) { throw new IOException("无法创建临时目录，请检查剩余空间",e); }
            try {
                DictionaryImport.Result result=job.run(app,stage);
                return access(db->{
                    if(!Objects.equals(before,previous(db,filename))) throw new IOException("词典已变更，请重新导入");
                    String id=UUID.randomUUID().toString().replace("-","");
                    ContentValues row=new ContentValues();
                    row.put("id",id); row.put("name",result.name()); row.put("filename",filename);
                    row.put("enabled",1); row.put("entries",result.count());
                    row.put("priority",before==null?top(db):DatabaseUtils.longForQuery(db,
                            "SELECT priority FROM dictionaries WHERE id=?",new String[]{before}));
                    File target=new File(dir,id);
                    try {
                        Files.move(new File(stage,"dictionary.kld").toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE);
                    } catch(IOException e) { throw new IOException("未能保存词典，请检查剩余空间",e); }
                    // One SQLite statement publishes the complete immutable file, never a partial index.
                    try { db.replaceOrThrow("dictionaries",null,row); }
                    catch(SQLiteException e) {
                        // If even reading the DB fails, defer cleanup to the next import.
                        if(!id.equals(previous(db,filename))) target.delete();
                        throw e;
                    }
                    if(before!=null) new File(dir,before).delete();
                    return new Imported(result.name(),result.count(),result.skipped());
                });
            } finally { Publication.delete(stage); }
        }
    }

    private static final String COLUMNS="term,meaning,book,example,hits,mastered,revision";
    private static Card read(Cursor c) {
        return new Card(c.getString(0),c.getString(1),c.getString(2),c.getString(3),
                c.getInt(4),c.getInt(5)!=0,c.getLong(6));
    }
    private static Card get(SQLiteDatabase db,String term) {
        try(Cursor c=db.rawQuery("SELECT "+COLUMNS+" FROM cards WHERE term=?",new String[]{term})) {
            return c.moveToFirst()?read(c):null;
        }
    }
    private static Card save(SQLiteDatabase db,Card card,int hits,boolean mastered) {
        ContentValues row=new ContentValues();
        row.put("term",card.term); row.put("meaning",card.meaning); row.put("book",card.book);
        row.put("example",card.example); row.put("hits",hits); row.put("mastered",mastered?1:0);
        long version=db.replaceOrThrow("cards",null,row);
        return new Card(card.term,card.meaning,card.book,card.example,hits,mastered,version);
    }

    Card lookup(String selected,String following,String example,String book) throws IOException {
        Lexicon query=new Lexicon(app,selected,following);
        return access(db->{
            Catalog catalog=readCatalog(db);
            Lexicon.Hit hit=query.lookup(app,dir,catalog.items);
            if(hit==null) return null;
            Card old=get(db,hit.term());
            boolean retain=old!=null && example.isEmpty() && book.isEmpty();
            Card card=new Card(hit.term(),Lexicon.clip(hit.meaning(),3800)+"\n\n"+hit.source(),
                    retain?old.book:Lexicon.clip(book,255),retain?old.example:Lexicon.clip(example,480),
                    old==null?0:old.hits,old!=null && old.mastered,old==null?0:old.revision);
            return catalog.manual?card:save(db,card,Math.min(100000000,card.hits+1),card.mastered);
        });
    }

    Card collect(Card card) throws IOException {
        return access(db->{
            Card existing=get(db,card.term);
            return existing!=null?existing:save(db,card,1,false);
        });
    }
    private static void check(SQLiteDatabase db,Card card) throws IOException {
        Card latest=get(db,card.term);
        if(latest==null || latest.revision!=card.revision) throw new IOException("这条生词已变更，请重新打开");
    }
    Card master(Card card,boolean learned) throws IOException {
        return access(db->{ check(db,card);return save(db,card,card.hits,learned); });
    }
    void remove(Card card) throws IOException {
        access(db->{ check(db,card);db.delete("cards","term=?",new String[]{card.term});return null; });
    }

    Batch list(String query,int filter,int offset,int limit) throws IOException {
        if(offset<0 || limit<1 || limit>100 || filter<0 || filter>2) throw new IOException("生词列表范围错误");
        return access(db->{
            String where=filter==0?" WHERE 1":" WHERE mastered="+(filter-1);
            String key=query.trim();
            String[] args=null;
            if(!key.isEmpty()) {
                where+=" AND (instr(lower(term),lower(?)) OR instr(lower(meaning),lower(?))"+
                        " OR instr(lower(book),lower(?)) OR instr(lower(example),lower(?)))";
                args=new String[]{key,key,key,key};
            }
            int total=(int)DatabaseUtils.longForQuery(db,"SELECT COUNT(*) FROM cards"+where,args);
            List<Card> items=new ArrayList<>();
            try(Cursor c=db.rawQuery("SELECT "+COLUMNS+" FROM cards"+where+
                    " ORDER BY mastered,revision DESC LIMIT "+limit+" OFFSET "+offset,args)) {
                while(c.moveToNext()) items.add(read(c));
            }
            return new Batch(items,total);
        });
    }
}
