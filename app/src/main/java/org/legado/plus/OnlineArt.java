// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Optional chapter sidecar. Offsets always address the original UTF-8 text.
 * Never persist a local path supplied by a rule or expose page URLs to DAV. */
final class OnlineArt {
    static final int IMAGE_BYTES=256*1024;
    private static final int PLACEMENTS=8, ENCODED=512*1024, NOTE_BYTES=128*1024;
    private final JSONArray images=new JSONArray(), notes=new JSONArray();
    private int inlineBytes, noteBytes;

    void append(JSONObject part,String page,int base,int length) throws JSONException {
        JSONArray refs=part.optJSONArray("references");
        for(int i=0;refs!=null && i<refs.length() && notes.length()<256;i++) {
            JSONObject ref=refs.optJSONObject(i);
            if(ref==null) continue;
            int a=ref.optInt("start",-1),b=ref.optInt("end",-1);
            String note=ref.optString("text","");
            if(a<0 || b<=a || b>length || note.isEmpty() || note.length()>NOTE_BYTES) continue;
            int size=note.getBytes(UTF_8).length;
            if(size+noteBytes>NOTE_BYTES) continue;
            noteBytes+=size;
            notes.put(new JSONObject().put("start",base+a).put("end",base+b).put("text",note));
        }
        JSONArray pictures=part.optJSONArray("images");
        if(pictures==null || page.getBytes(UTF_8).length>=4096) return;
        for(int i=0;i<pictures.length() && images.length()<PLACEMENTS;i++) {
            JSONObject input=pictures.optJSONObject(i);
            if(input==null) continue;
            int offset=input.optInt("offset",-1);
            if(offset<0 || offset>length) continue;
            String url=input.optString("url","");
            if(url.startsWith("data:image/")) {
                int marker=url.indexOf(";base64,");
                if(marker<0 || marker>48 || url.length()-marker-8>(IMAGE_BYTES+2)/3*4 ||
                        inlineBytes+url.length()>ENCODED+PLACEMENTS*56) continue;
                inlineBytes+=url.length();
            } else {
                url=OnlineRequest.illustrationUrl(page,url);
                if(url.isEmpty()) continue;
            }
            images.put(new JSONObject().put("url",url).put("page",page).put("offset",base+offset));
        }
    }

    JSONObject document(String text,String account,SourceRule rule) throws JSONException {
        JSONObject meta=new JSONObject();
        if(notes.length()>0) meta.put("notes",notes);
        if(images.length()>0) meta.put("illustrations",images).put("account",Wire.digest(account))
                .put("headers",rule.coverVersion());
        return new JSONObject().put("text",text).put("meta",meta);
    }

    static final class TooLarge extends IOException {}
    record Image(String path,boolean limited) {
        boolean ready() {return !path.isEmpty();}
    }
    private static final Image MISSING=new Image("",false),LIMITED=new Image("",true);

    // Validate dimensions and decode once at download. Later reads only check
    // the small digest, leaving full pixel decoding to the visible view.
    private static boolean valid(File file) {
        if(!file.isFile() || file.length()==0 || file.length()>IMAGE_BYTES) return false;
        BitmapFactory.Options opts=new BitmapFactory.Options();
        opts.inJustDecodeBounds=true;
        BitmapFactory.decodeFile(file.getPath(),opts);
        if(opts.outWidth<2 || opts.outHeight<2 || opts.outWidth>16384 || opts.outHeight>16384 ||
                (long)opts.outWidth*opts.outHeight>32000000) return false;
        opts.inJustDecodeBounds=false;
        opts.inSampleSize=1;
        while(Math.max(opts.outWidth,opts.outHeight)/opts.inSampleSize>256) opts.inSampleSize*=2;
        Bitmap preview=BitmapFactory.decodeFile(file.getPath(),opts);
        if(preview==null) return false;
        preview.recycle();
        return true;
    }

    static boolean changed(Context c,OnlineBook book,JSONObject doc) {
        try {
            if(!doc.optString("account").equals(Wire.digest(DavAccount.get(c).id))) return true;
            SourceRule rule=Sources.load(c).rules.get(book.sourceUrl);
            return rule!=null && !rule.coverVersion().equals(doc.optString("headers"));
        } catch(IOException unavailable) { return false; }
    }

    private static SourceRule active(Context c,OnlineBook book,JSONObject doc) throws IOException {
        SourceRule r=Sources.load(c).rules.get(book.sourceUrl);
        if(!doc.optString("account").equals(Wire.digest(DavAccount.get(c).id)) ||
                r==null || !r.item.enabled || !r.binding().equals(book.source) ||
                !r.coverVersion().equals(doc.optString("headers"))) throw new IOException("书源已变更");
        return r;
    }

    private static byte[] digest(File file) throws IOException {
        return TxtIndex.sha256().digest(OnlineBook.read(file,IMAGE_BYTES));
    }

    private static boolean cached(File file,File stamp,boolean verify) {
        if(!file.isFile() || !stamp.isFile()) return false;
        try {return Arrays.equals(digest(file),OnlineBook.read(stamp,32)) && (!verify || valid(file));}
        catch(IOException broken) {return false;}
    }

    private static void fetch(Context c,OnlineBook book,JSONObject doc,JSONObject row,File file,File stamp,int remaining)
            throws Exception {
        OnlineRequest.check();
        String url=row.getString("url"),page=row.getString("page");
        SourceRule rule=active(c,book,doc);
        File stage=File.createTempFile("inline-", ".part",file.getParentFile());
        try {
            if(url.startsWith("data:image/")) {
                int marker=url.indexOf(";base64,");
                if(marker<0 || marker>48 || url.length()-marker-8>(IMAGE_BYTES+2)/3*4) return;
                Files.write(stage.toPath(),Base64.getDecoder().decode(url.substring(marker+8)));
            } else {
                OnlineRequest.downloadIllustration(c,rule.coverOptions(),page,url,stage);
            }
            OnlineRequest.check();
            if((stage.length()+2)/3*4>remaining) throw new TooLarge();
            if(!valid(stage) ||
                    !active(c,book,doc).version.equals(rule.version)) return;
            byte[] sum=digest(stage);
            synchronized(c.getSharedPreferences("books-v1",0)) {
                book.requireCurrent(c);
                Files.move(stage.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                OnlineBook.publish(stamp,sum);
            }
        } finally {stage.delete();}
    }

    // Return paths by placement, including duplicates, without modifying the
    // chapter object shared with the reader. One request per unique image.
    static Image[] resolve(Context c,OnlineBook book,JSONObject doc,boolean repair) {
        return resolve(c,book,doc,repair,null);
    }

    static Image[] resolve(Context c,OnlineBook book,JSONObject doc,boolean repair,
                           java.util.function.BiConsumer<Integer,Image> onImage) {
        return resolve(c,book,doc,repair,onImage,false);
    }

    // Decode previews only during an explicit check or repair. Ordinary page
    // rendering still relies on the verified digest and its own image loader.
    static Image[] inspect(Context c,OnlineBook book,JSONObject doc,boolean repair) {
        return resolve(c,book,doc,repair,null,true);
    }

    private static Image[] resolve(Context c,OnlineBook book,JSONObject doc,boolean repair,
                           java.util.function.BiConsumer<Integer,Image> onImage,boolean verify) {
        JSONArray rows=doc.optJSONArray("illustrations");
        Image[] paths=new Image[rows==null?0:Math.min(PLACEMENTS,rows.length())];
        Map<String,Image> seen=new HashMap<>();
        int remaining=ENCODED;
        for(int i=0;i<paths.length;i++) {
            JSONObject row=rows.optJSONObject(i);
            paths[i]=MISSING;
            if(row==null || Thread.currentThread().isInterrupted()) continue;
            String key=Wire.digest(doc.optString("account")+"\n"+doc.optString("headers")+"\n"+
                    book.sourceUrl+"\n"+row.optString("url"));
            File file=book.image(key);
            File stamp=new File(file.getPath()+".sha256");
            File limit=new File(file.getPath()+".limit");
            if(seen.containsKey(key)) paths[i]=seen.get(key);
            else {
                try {
                    boolean ready=cached(file,stamp,verify);
                    // Negative-cache size failures for this budget. A larger
                    // budget in a different chapter may still admit the picture.
                    if(!ready && (remaining<=0 || limited(limit,remaining))) paths[i]=LIMITED;
                    else if(!ready && repair) {
                        OnlineBook.acquire(file);
                        try {
                            ready=cached(file,stamp,verify);
                            if(!ready) {
                                fetch(c,book,doc,row,file,stamp,remaining);
                                ready=cached(file,stamp,verify);
                            }
                        } finally { OnlineBook.release(file); }
                    }
                    if(ready) {
                        int cost=(int)((file.length()+2)/3*4);
                        if(cost<=remaining) {
                            remaining-=cost;
                            paths[i]=new Image(file.getAbsolutePath(),false);
                        } else paths[i]=LIMITED;
                    }
                } catch(TooLarge size) {
                    paths[i]=LIMITED;
                    try {OnlineBook.publish(limit,Integer.toString(remaining).getBytes(UTF_8));}
                    catch(IOException ignored) {}
                } catch(Exception | OutOfMemoryError unavailable) {
                    // Retry only on user request or the next open, never in a draw loop.
                }
                seen.put(key,paths[i]);
            }
            if(onImage!=null && !Thread.currentThread().isInterrupted()) onImage.accept(i,paths[i]);
        }
        return paths;
    }

    private static boolean limited(File limit,int remaining) {
        long age=System.currentTimeMillis()-limit.lastModified();
        if(age<0 || age>=86400000L || !limit.isFile()) return false;
        try {return Integer.parseInt(new String(OnlineBook.read(limit,8),UTF_8))>=remaining;}
        catch(IOException | NumberFormatException broken) {return false;}
    }
}
