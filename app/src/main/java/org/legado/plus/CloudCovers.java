// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.util.LruCache;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import org.json.JSONObject;
import org.legado.plus.Books.Book;

/** Synced covers take precedence over each publication's embedded cover. */
final class CloudCovers {
    private static final int MAX=208*1024, BATCH=16;
    private static final Pattern HASH=Pattern.compile("[0-9a-f]{64}");
    private static final ExecutorService DISK=Executors.newSingleThreadExecutor();
    private static final Set<String> INVALID=ConcurrentHashMap.newKeySet();
    private static final LruCache<String,Bitmap> CACHE=new LruCache<String,Bitmap>(4*1024*1024) {
        @Override protected int sizeOf(String key,Bitmap bitmap) { return bitmap.getAllocationByteCount(); }
    };

    private CloudCovers() {}

    private static SharedPreferences index(Context c,String account) {
        return c.getSharedPreferences("cover-index-"+account,Context.MODE_PRIVATE);
    }

    private static File file(Context c,String account,String hash) {
        return new File(new File(c.getCacheDir(),"covers-"+account),hash+".png");
    }

    static void bind(Context c,Book b,FrameLayout tile) {
        if(!b.cloud && !b.kindle) return;
        View art=tile.getChildAt(0);
        // Intrinsic PNG dimensions must not stretch a grid cell or displace its badge.
        ImageView image=new ImageView(c) {
            private boolean requested;
            @Override protected void onMeasure(int width,int height) {
                setMeasuredDimension(art.getMeasuredWidth(),art.getMeasuredHeight());
            }
            @Override protected void onDraw(Canvas canvas) {
                if(!requested) {
                    requested=true;
                    DISK.execute(()->load(getContext().getApplicationContext(),b,this));
                }
                super.onDraw(canvas);
            }
        };
        image.setElevation(art.getElevation());
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tile.addView(image,1,new FrameLayout.LayoutParams(-1,-1));
    }

    private static void load(Context app,Book book,ImageView image) {
        String account=DavAccount.get(app).id;
        Bitmap remote=null;
        if(HASH.matcher(account).matches()) {
            String hash=index(app,account).getString(book.id,"");
            if(HASH.matcher(hash).matches()) {
                remote=cached(app,account,hash);
                if(remote==null) INVALID.add(account+hash);
            }
        }
        Bitmap bitmap=remote!=null ? remote : embedded(app,book);
        if(bitmap==null) return;
        image.post(()->{
            if(!image.isAttachedToWindow() || !account.equals(DavAccount.get(app).id)) return;
            GradientDrawable white=new GradientDrawable();
            white.setColor(0xffffffff);
            white.setCornerRadius(4*image.getResources().getDisplayMetrics().density);
            image.setBackground(white);
            image.setClipToOutline(true);
            image.setImageBitmap(bitmap);
        });
    }

    private static Bitmap embedded(Context app,Book book) {
        if(book.cloud || !book.rich) return null;
        // The local id hashes the immutable original. Never put this fallback
        // into a WebDAV account's thumbnail index or mask a future cover edit.
        String key="embedded:"+book.id;
        Bitmap bitmap=CACHE.get(key);
        if(bitmap!=null) return bitmap;
        try {
            File file=new Books(app).cover(book);
            if(file==null || !file.isFile() || file.length()>32L*1024*1024) return null;
            try(FileInputStream in=new FileInputStream(file)) {
                BitmapFactory.Options opts=new BitmapFactory.Options();
                opts.inJustDecodeBounds=true;
                BitmapFactory.decodeFileDescriptor(in.getFD(),null,opts);
                if(opts.outWidth<2 || opts.outHeight<2 || opts.outWidth>65535 || opts.outHeight>65535 ||
                   !("image/jpeg".equals(opts.outMimeType) || "image/png".equals(opts.outMimeType))) return null;
                // Match the maximum shelf thumbnail dimensions without first
                // decoding a full-resolution comic page into memory.
                int sample=1;
                while(opts.outWidth>360*sample || opts.outHeight>540*sample) sample*=2;
                opts.inJustDecodeBounds=false;
                opts.inSampleSize=sample;
                opts.inPreferredConfig=Bitmap.Config.RGB_565;
                bitmap=BitmapFactory.decodeFileDescriptor(in.getFD(),null,opts);
                if(bitmap!=null) CACHE.put(key,bitmap);
                return bitmap;
            }
        } catch(IOException | RuntimeException unreadable) {
            // A damaged cover or an expired temporary book keeps its title tile.
            return null;
        }
    }

    private static Bitmap cached(Context c,String account,String hash) {
        Bitmap found=CACHE.get(account+hash);
        if(found!=null) return found;
        File f=file(c,account,hash);
        if(f.length()<45 || f.length()>MAX) return null;
        try {
            Bitmap bitmap=decode(Files.readAllBytes(f.toPath()),hash);
            if(bitmap!=null) CACHE.put(account+hash,bitmap);
            return bitmap;
        } catch(IOException badCache) { return null; }
    }

    // Check the PNG envelope before Android can allocate a pixel buffer. Some
    // platform decoders accept partial PNGs, so verify chunk boundaries and CRCs too.
    private static Bitmap decode(byte[] bytes,String hash) {
        if(bytes.length<45 || bytes.length>MAX || !Wire.hex(TxtIndex.sha256().digest(bytes)).equals(hash))
            return null;
        ByteBuffer png=ByteBuffer.wrap(bytes);
        if(png.getLong()!=0x89504e470d0a1a0aL || png.getInt(8)!=13 || png.getInt(12)!=0x49484452)
            return null;
        int width=png.getInt(16),height=png.getInt(20);
        if(width<2 || height<2 || width>360 || height>540) return null;
        CRC32 crc=new CRC32();
        boolean end=false;
        while(png.remaining()>=12) {
            int size=png.getInt();
            if(size<0 || size>png.remaining()-8) return null;
            crc.reset();
            crc.update(bytes,png.position(),size+4);
            int type=png.getInt();
            png.position(png.position()+size);
            if(png.getInt()!=(int)crc.getValue()) return null;
            if(type==0x49454e44) { end=size==0 && !png.hasRemaining();break; }
        }
        if(!end) return null;
        BitmapFactory.Options opts=new BitmapFactory.Options();
        opts.inPreferredConfig=Bitmap.Config.RGB_565;
        Bitmap result=BitmapFactory.decodeByteArray(bytes,0,bytes.length,opts);
        return result!=null && result.getWidth()==width && result.getHeight()==height ? result : null;
    }

    private static boolean fetch(Context c,String account,Dav dav,String hash) throws Exception {
        String encoded=dav.scalar("cover_thumbnail_"+hash);
        if(encoded==null || encoded.length()>((MAX+2)/3)*4 || encoded.length()%4!=0) return false;
        byte[] bytes=Base64.getDecoder().decode(encoded);
        Bitmap image=decode(bytes,hash);
        if(image==null) return false;
        File target=file(c,account,hash);
        File directory=target.getParentFile();
        if(!directory.isDirectory() && !directory.mkdirs()) return false;
        File temp=File.createTempFile("cover-",".tmp",directory);
        try {
            Files.write(temp.toPath(),bytes);
            Files.move(temp.toPath(),target.toPath(),StandardCopyOption.REPLACE_EXISTING);
            CACHE.put(account+hash,image);
            return true;
        } finally { temp.delete(); }
    }

    // Called by the optional cover worker, never the reading-position exchange.
    static void refresh(Context c,String account,Dav dav) throws Exception {
        if(!HASH.matcher(account).matches() || !account.equals(DavAccount.get(c).id)) return;
        List<Book> books=CloudShelf.visible(c,new Books(c).list());
        if(books.stream().noneMatch(b->b.kindle || b.cloud)) return;
        JSONObject originals=dav.read("shelf_covers_v1");
        JSONObject edits=dav.read("cover_edits_v1");
        if(originals==null && edits==null) return;
        SharedPreferences saved=index(c,account);
        SharedPreferences.Editor update=saved.edit();
        boolean changed=false;
        Set<String> attempted=new HashSet<>();
        for(Book book:books) {
            if(!book.cloud && !book.kindle) continue;
            if(!account.equals(DavAccount.get(c).id)) return;
            String id=CloudShelf.id(book.id);
            if(!id.matches("[a-f0-9]{32}")) continue;
            String key="revision:"+id;
            long previous=saved.getLong(key,0),revision=0;
            Object custom=null;
            if(edits!=null && edits.has(id)) {
                JSONObject row=edits.optJSONObject(id);
                if(row==null || row.length()!=2 || !row.has("value")) continue;
                Object number=row.opt("revision");
                if(!(number instanceof Long || number instanceof Integer)) continue;
                revision=((Number)number).longValue();
                if(revision<=0 || revision==Long.MAX_VALUE) continue;
                if(!row.isNull("value")) custom=row.opt("value");
            }
            // A reset (null value) reveals the original thumbnail again.
            if(revision<previous) continue;
            String base=book.id.startsWith("local://")?book.id.substring(8):"";
            Object value=custom!=null ? custom :
                    originals!=null && HASH.matcher(base).matches() ? originals.opt(base) : null;
            String old=saved.getString(book.id,"");
            if(value==null) {
                if(revision>previous || !old.isEmpty()) {
                    update.remove(book.id).putLong(key,revision);
                    changed=true;
                }
                continue;
            }
            if(!(value instanceof String) || !HASH.matcher((String)value).matches()) continue;
            String hash=(String)value;
            // Repeated exchanges must not decode every image on a large shelf.
            // A failed lazy decode requests a retry on the next exchange.
            if(old.equals(hash) && previous==revision && !INVALID.contains(account+hash)) {
                long size=file(c,account,hash).length();
                if(size>=45 && size<=MAX) continue;
            }
            boolean fetched=false;
            if(cached(c,account,hash)==null) {
                if(attempted.size()>=BATCH || !attempted.add(hash)) continue;
                try {
                    if(!fetch(c,account,dav,hash)) continue;
                    fetched=true;
                } catch(Exception unavailable) {
                    // A broken thumbnail must not block other books or invalidate a good cover.
                    continue;
                }
            }
            INVALID.remove(account+hash);
            if(fetched || !old.equals(hash) || revision!=previous) {
                update.putString(book.id,hash).putLong(key,revision);
                changed=true;
            }
        }
        if(changed && account.equals(DavAccount.get(c).id)) {
            update.apply();
            DavAccount.prefs(c).edit().putLong("refresh",SystemClock.elapsedRealtimeNanos()).apply();
        }
    }
}
