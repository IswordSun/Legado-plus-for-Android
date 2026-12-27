// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import java.io.*;
import java.nio.file.Files;
import static java.nio.charset.StandardCharsets.UTF_8;
import org.json.*;
import org.legado.plus.Books.Book;

/** Only compiled by --plus-lab. Commands are written to app-private files by adb run-as. */
final class DavReplay {
    static void launch(Activity home) {
        File request=new File(home.getFilesDir(),"dav-request");
        if(!request.isFile() || !home.getPackageName().equals("org.legado.plus.lab")) return;
        try {
            JSONObject job=new JSONObject(new String(Files.readAllBytes(request.toPath()),UTF_8));
            Files.delete(request.toPath());
            Context app=home.getApplicationContext();
            new Thread(()->execute(app,job)).start();
        } catch(Exception e) { throw new IllegalStateException(e); }
    }
    private static void execute(Context c,JSONObject job) {
        try {
            int port=job.getInt("port");
            if(port<=1024 || port>=65536) throw new Exception("port");
            String url="http://127.0.0.1:"+port+"/dav/",op=job.getString("op"),id=job.optString("id");
            Books store=new Books(c);
            if(op.equals("connect")) {
                Sync.configure(c,url,"reader","example",true,true,true,(b,s,ok)->record(c,job,s,ok));
                return;
            }
            if(!url.equals(DavAccount.get(c).url)) throw new Exception("not a lab account");
            Book b=find(c,id);
            if(op.equals("open")) {
                Sync.open(c,b,(book,s,ok)->record(c,job,s,ok));
                return;
            }
            if(op.equals("keep")) store.keep(b);
            if(op.equals("file")) {
                String type=Publication.format(job.getString("format"));
                File sample=new File(c.getFilesDir(), "sample."+type);
                b=store.add(android.net.Uri.fromFile(sample));
                if(!b.id.equals(id)) throw new Exception("unexpected hash");
                CloudShelf.membership(c,b,false);
            }
            if(op.equals("import")) {
                byte[] raw=job.getString("raw").getBytes(UTF_8);
                b=store.addCloud(new ByteArrayInputStream(raw),id,"星港样书","虚构作者");
                CloudShelf.membership(c,b,false);
            }
            if(op.equals("remove") || op.equals("restore")) {
                for(Book local:store.list()) if(local.id.equals(id)) b=local;
                CloudShelf.membership(c,b,op.equals("remove"));
            }
            if(op.equals("edit")) {
                int index=job.getInt("index");
                TxtPosition p=new TxtPosition(id,b.spine(index),store.chapters(b).get(index),store.read(b,index),b.rich,b.fixed(index));
                String quote=job.getString("quote");
                int start=p.body.indexOf(quote);
                if(start<0) throw new Exception("anchor");
                Sync.reading(c,id,true);
                if(job.optBoolean("bookmarkOnly")) {
                    Marks.add(c,id,p,start,start,"");
                } else if(job.has("note")) {
                    Marks.add(c,id,p,start,start,"");
                    Marks.add(c,id,p,start,start+quote.length(),job.getString("note"));
                }
                store.resume(b,index,start,50,System.currentTimeMillis());
                Sync.saved(c,b,index,start,false);
                Sync.reading(c,id,false);
            }
            if(op.equals("delete")) for(Marks.Entry e:Marks.list(c,id))
                if(e.note.equals(job.getString("note"))) Marks.remove(c,id,e);
            if(op.equals("resolve")) {
                JSONObject pos=conflicts(c).getJSONObject(Wire.bindingId(id)).getJSONObject("positions");
                for(java.util.Iterator<String> it=pos.keys();it.hasNext();) {
                    String key=it.next();
                    if(pos.getJSONObject(key).getString("chapter").equals(id+"/"+job.getInt("index")))
                        Sync.resolve(c,Wire.bindingId(id),pos,key);
                }
            }
            if(op.equals("state") || op.equals("probe")) record(c,job,"snapshot",true);
            else Sync.now(c,(book,s,ok)->record(c,job,s,ok));
        } catch(Exception e) { record(c,job,e.toString(),false); }
    }
    private static Book find(Context c,String id) {
        for(Book b:CloudShelf.visible(c,new Books(c).list())) if(b.id.equals(id)) return b;
        return null;
    }
    private static JSONObject conflicts(Context c) throws Exception {
        return new JSONObject(CloudShelf.journal(c,DavAccount.get(c).id).getString("conflicts","{}"));
    }
    private static void record(Context c,JSONObject job,String status,boolean ok) {
        try {
            String id=job.optString("id");
            JSONObject reply=new JSONObject().put("ok",ok).put("status",status).put("token",job.getString("token"))
                    .put("conflicts",conflicts(c).length());
            Book b=find(c,id);
            if(b!=null) {
                reply.put("cloud",b.cloud).put("temporary",b.temporary).put("name",b.title);
                if(b.kindle) {
                    reply.put("format",b.format).put("count",b.count);
                    if("probe".equals(job.optString("op"))) {
                        Books books=new Books(c);
                        JSONObject page=books.page(b,job.getInt("index"),job.optInt("width",800),
                                job.optInt("height",1200),job.optBoolean("single"));
                        reply.put("page",page).put("navigation",books.navigation(b));
                        if(page.has("fonts")) {
                            ReaderFonts fonts=new ReaderFonts(page);
                            int family=page.getJSONArray("fonts").getJSONObject(0).getInt("family");
                            android.graphics.Paint paint=new android.graphics.Paint();
                            paint.setTextSize(48);
                            reply.put("defaultWidth",paint.measureText("TIDE"));
                            android.graphics.Typeface face=fonts.face(family,android.graphics.Typeface.NORMAL);
                            reply.put("loaded",face!=null);
                            paint.setTypeface(face);
                            reply.put("embeddedWidth",paint.measureText("TIDE"));
                        }
                    }
                    int offset=c.getSharedPreferences("home",0).getInt("offset:"+id,0);
                    reply.put("position",new Books(c).anchor(b,b.chapter,offset,b.percent==100));
                    JSONArray marks=new JSONArray();
                    for(Marks.Entry e:Marks.list(c,id))
                        marks.put(new JSONObject().put("bookmark",e.bookmark()).put("start",e.start)
                            .put("quote",e.quote).put("note",e.note).put("index",e.index));
                    reply.put("marks",marks);
                }
            }
            Files.write(new File(c.getFilesDir(),"dav-result").toPath(),reply.toString().getBytes(UTF_8));
        } catch(Exception e) { throw new IllegalStateException(e); }
    }
}
