// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.os.SystemClock;
import java.io.*;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.IntConsumer;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import org.legado.plus.Books.Book;

/** Export from a verified offline snapshot. There is deliberately no network fallback. */
final class OnlineExport {
    private OnlineExport() {}

    record Result(File file, String name, int exported, int total, int images, int missing, int unknown,
                  String account, Book book, String bookUrl) {
        void check(Context c) throws IOException { validate(c, account, book); }
    }

    private static void validate(Context c, String account, Book book) throws IOException {
        if (!account.equals(DavAccount.get(c).id) || !account.isEmpty() &&
                CloudShelf.journal(c,account).getBoolean("hidden:"+CloudShelf.id(book.id),false))
            throw new Online.Problem("账号或书架已变动，请重新导出");
        book.online.requireCurrent(c);
    }

    private static String name(Book book, boolean partial, boolean epub) {
        StringBuilder stem = new StringBuilder();
        for (int i=0; i<book.title.length() && stem.length()<48;) {
            int ch=book.title.codePointAt(i);
            i+=Character.charCount(ch);
            if (Character.isISOControl(ch) || Character.getType(ch)==Character.FORMAT ||
                    "\\/:*?\"<>|".indexOf(ch)>=0) ch='＿';
            if (stem.length()==0 && (ch=='.' || Character.isWhitespace(ch))) continue;
            stem.appendCodePoint(ch);
        }
        String title=stem.toString().replaceFirst("[. ]+$","");
        return (title.isEmpty()?"离线书籍":title)+(partial?"（部分缓存）":"")+(epub?".epub":".txt");
    }

    // All exports run in the main process. Recover only leftover stages from a previous process.
    private static boolean started;
    private static synchronized File stage(Context c) throws IOException {
        File dir=new File(c.getCacheDir(),"offline-export");
        if (!dir.isDirectory() && !dir.mkdir() && !dir.isDirectory()) throw new IOException();
        if (!started) {
            File[] leftovers=dir.listFiles(f->f.getName().startsWith("book-") && f.getName().endsWith(".part"));
            if (leftovers!=null) for (File old:leftovers) old.delete();
            started=true;
        }
        return File.createTempFile("book-", ".part",dir);
    }

    static Result create(Context c, Book book, boolean epub, IntConsumer progress) throws IOException {
        return create(c,book,epub,false,progress);
    }

    static Result create(Context c, Book book, boolean epub, boolean forKindle, IntConsumer progress) throws IOException {
        if (book==null || book.online==null) throw new Online.Problem("仅在线书籍可导出缓存");
        String account=DavAccount.get(c).id;
        validate(c, account, book);
        OnlineBook local=book.online;
        local.checkCatalog();
        List<String> titles=local.titles();
        File temp=stage(c);
        boolean complete=false;
        try {
            int saved=0, unknown=0;
            long last=SystemClock.elapsedRealtime();
            int images=0, missing=0;
            MessageDigest hash=forKindle?TxtIndex.sha256():null;
            try (FileOutputStream file=new FileOutputStream(temp);
                 OutputStream out=new BufferedOutputStream(hash==null?file:new DigestOutputStream(file,hash),65536);
                 OfflineEpub archive=epub?new OfflineEpub(out):null) {
                if (!epub) {
                    line(out,book.title);
                    if (!book.author.isEmpty()) line(out,"作者　"+book.author);
                }
                for (int i=0; i<book.count; i++) {
                    OnlineRequest.check();
                    String text=local.read(c,i,false);
                    if (text!=null) {
                        JSONObject doc=local.metadata(c,i,text);
                        if (doc.optBoolean("canRefresh")) unknown++;
                        List<Insert> marks=inserts(doc);
                        byte[] body=text.getBytes(UTF_8);
                        if (epub) {
                            OnlineArt.Image[] art=OnlineArt.inspect(c,local,doc,false);
                            archive.chapter(titles.get(i),body,marks,art);
                        } else {
                            plain(out,titles.get(i),body,marks);
                        }
                        saved++;
                    }
                    long now=SystemClock.elapsedRealtime();
                    if (i+1==book.count || now-last>=150 || (i+1)%100==0) {
                        validate(c,account,book);
                        if (progress!=null) progress.accept(i+1);
                        last=now;
                    }
                }
                if (saved==0) throw new Online.Problem("没有可导出的正文，请先下载章节");
                String coverage="已导出 "+saved+" / "+book.count+" 章";
                if (epub) {
                    images=archive.images;
                    missing=archive.missing;
                    if (missing>0) coverage+="，缺图 "+missing+" 处";
                    if (unknown>0) coverage+="，"+unknown+" 章未能核对插图和脚注";
                    archive.finish(book,coverage);
                } else if (saved<book.count) line(out,"\n"+coverage+"，其余章节没有可用缓存。");
            }
            if (temp.length()>0xffffffffL) throw new Online.Problem("导出文件过大，无法在 Kindle 上使用");
            validate(c,account,book);
            local.checkCatalog();
            Result result=new Result(temp,name(book,saved<book.count,epub),saved,book.count,images,missing,
                    unknown,account,book,hash==null?null:"local://"+Wire.hex(hash.digest()));
            complete=true;
            return result;
        } finally {
            if (!complete) temp.delete();
        }
    }

    // Offsets in the sidecar address the original UTF-8 bytes. Pictures take no
    // space in the source, even when several of them share the very same offset.
    record Insert(int start, int end, int picture, String note) {
        boolean fits(byte[] text, int cursor) {
            return start>=cursor && start<=end && end<=text.length &&
                    boundary(text,start) && boundary(text,end);
        }
        private static boolean boundary(byte[] bytes,int pos) {
            return pos==bytes.length || (bytes[pos]&0xc0)!=0x80;
        }
    }

    private static List<Insert> inserts(JSONObject doc) {
        List<Insert> list=new ArrayList<>();
        JSONArray pictures=doc.optJSONArray("illustrations"), notes=doc.optJSONArray("notes");
        for (int i=0; pictures!=null && i<Math.min(8,pictures.length()); i++) {
            JSONObject row=pictures.optJSONObject(i);
            if (row==null) continue;
            int at=row.optInt("offset",-1);
            list.add(new Insert(at,at,i,null));
        }
        for (int i=0; notes!=null && i<Math.min(256,notes.length()); i++) {
            JSONObject row=notes.optJSONObject(i);
            if (row==null) continue;
            int start=row.optInt("start",-1), end=row.optInt("end",-1);
            String note=row.optString("text","");
            if (end>start && !note.isEmpty()) list.add(new Insert(start,end,-1,note));
        }
        list.sort(Comparator.comparingInt(Insert::start));
        return list;
    }

    private static void line(OutputStream out,String text) throws IOException {
        out.write(text.getBytes(UTF_8));
        out.write('\n');
    }

    private static void plain(OutputStream out,String title,byte[] body,List<Insert> marks) throws IOException {
        line(out,"\n"+title+"\n");
        int cursor=0;
        List<String> notes=new ArrayList<>();
        for (Insert insert:marks) {
            if (!insert.fits(body,cursor)) continue;
            out.write(body,cursor,insert.end-cursor);
            if (insert.note!=null) notes.add(insert.note);
            else out.write("〔插图〕".getBytes(UTF_8));
            cursor=insert.end;
        }
        out.write(body,cursor,body.length-cursor);
        out.write('\n');
        if (!notes.isEmpty()) {
            line(out,"\n脚注");
            for (String note:notes) line(out,note);
        }
    }
}
