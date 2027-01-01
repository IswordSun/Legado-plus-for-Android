// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import org.legado.plus.Books.Book;

/** Synced covers take precedence over each publication's embedded cover. */
final class CloudCovers {
    static final int MAX=208*1024;
    private static final Pattern HASH=Pattern.compile("[0-9a-f]{64}");
    private static final ExecutorService DISK=Executors.newSingleThreadExecutor();
    private static final Set<String> INVALID=ConcurrentHashMap.newKeySet();
    private static final CoverCache CACHE=new CoverCache();

    private CloudCovers() {}

    static SharedPreferences index(Context c,String account) {
        return c.getSharedPreferences("cover-index-"+account,Context.MODE_PRIVATE);
    }

    private static File durable(Context c,String account,String hash) {
        return new File(new File(c.getNoBackupFilesDir(),"covers-"+account),hash+".png");
    }

    private static File file(Context c,String account,String hash) {
        File kept=durable(c,account,hash);
        if(kept.isFile()) return kept;
        return new File(new File(c.getCacheDir(),"covers-"+account),hash+".png");
    }

    static void bind(Context c,Book b,FrameLayout tile) {
        if(!b.cloud && !b.kindle) return;
        String account=DavAccount.get(c).id;
        Context app=c.getApplicationContext();
        layer(c,tile,image->{
            if(!account.equals(DavAccount.get(app).id)) return;
            // Rebind the final cover before the first frame, including after a sync
            // notification rebuilt the shelf. A lower-priority hit is provisional.
            SharedPreferences index=index(app,account);
            boolean original=custom(index,b).isEmpty();
            if(original && b.online!=null) {
                Bitmap ready=OnlineCovers.peek(account,b.online,b.online.coverUrl);
                if(ready!=null) { paint(image,ready);return; }
                Bitmap fallback=OnlineCovers.peek(account,b.online,b.online.coverFallback);
                if(fallback!=null) {
                    paint(image,fallback);
                    // A previous failure may have recovered. Retry the preferred
                    // image using the ordinary backoff without erasing this one.
                    DISK.execute(()->OnlineCovers.bind(image,account,b));
                    return;
                }
            }
            if(original && !b.cloud && b.rich) {
                Bitmap embedded=CACHE.get("embedded:"+b.id);
                if(embedded!=null) { paint(image,embedded);return; }
            }
            String hash=index.getString(b.id,"");
            Bitmap thumb=hash.isEmpty()?null:CACHE.get(account+hash);
            if(thumb!=null) {
                paint(image,thumb);
                if(!original || ((b.cloud || !b.rich) && b.online==null)) return;
            }
            DISK.execute(()->load(app,b,account,image));
        });
    }

    static void layer(Context c,FrameLayout tile,java.util.function.Consumer<ImageView> start) {
        View art=tile.getChildAt(0);
        // Intrinsic PNG dimensions must not stretch a grid cell or displace its badge.
        ImageView image=new ImageView(c) {
            @Override protected void onMeasure(int width,int height) {
                setMeasuredDimension(art.getMeasuredWidth(),art.getMeasuredHeight());
            }
            @Override protected void onAttachedToWindow() {
                super.onAttachedToWindow();
                start.accept(this);
            }
        };
        image.setElevation(art.getElevation());
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tile.addView(image,1,new FrameLayout.LayoutParams(-1,-1));
    }

    private static void load(Context app,Book book,String account,ImageView image) {
        // A downloaded book may already have the color original while a
        // pre-upgrade DAV account still holds a gray thumbnail. A deliberate
        // cover edit always wins, even if the picture itself is monochrome.
        boolean original=custom(index(app,account),book).isEmpty();
        Bitmap bitmap=original?embedded(app,book):null;
        if(bitmap==null && (account.isEmpty() || HASH.matcher(account).matches())) {
            String hash=index(app,account).getString(book.id,"");
            if(HASH.matcher(hash).matches()) {
                bitmap=cached(app,account,hash);
                if(bitmap==null) INVALID.add(account+hash);
            }
        }
        if(bitmap==null && !original) bitmap=embedded(app,book);
        if(bitmap!=null) show(image,account,bitmap,null);
        if(book.online!=null && original)
            OnlineCovers.bind(image,account,book);
    }

    static void show(ImageView image,String account,Bitmap bitmap,Book originalFor) {
        Context app=image.getContext().getApplicationContext();
        image.post(()->{
            if(originalFor!=null && !custom(index(app,account),originalFor).isEmpty()) return;
            if(!image.isAttachedToWindow() || !account.equals(DavAccount.get(app).id)) return;
            paint(image,bitmap);
        });
    }

    private static void paint(ImageView image,Bitmap bitmap) {
        if(image.getDrawable() instanceof BitmapDrawable d && d.getBitmap()==bitmap) return;
        if(image.getBackground()==null) {
            GradientDrawable white=new GradientDrawable();
            white.setColor(0xffffffff);
            white.setCornerRadius(4*image.getResources().getDisplayMetrics().density);
            image.setBackground(white);
            image.setClipToOutline(true);
        }
        image.setImageBitmap(bitmap);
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
    static boolean valid(byte[] bytes,String hash) {
        Bitmap image=decode(bytes,hash);
        if(image==null) return false;
        image.recycle();
        return true;
    }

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

    static String digest(byte[] png) { return Wire.hex(TxtIndex.sha256().digest(png)); }

    static byte[] read(Context c,String account,String hash) throws IOException {
        File f=file(c,account,hash);
        if(f.length()<45 || f.length()>MAX) throw new IOException("thumbnail size");
        byte[] bytes=Files.readAllBytes(f.toPath());
        if(decode(bytes,hash)==null) throw new IOException("thumbnail integrity");
        return bytes;
    }

    // A pending user choice must survive cache eviction and offline restarts.
    static void store(Context c,String account,String hash,byte[] bytes,boolean durable) throws IOException {
        Bitmap image=decode(bytes,hash);
        if(image==null) throw new Dav.Problem("封面无效，请重新选择");
        File target=durable?durable(c,account,hash):file(c,account,hash);
        File directory=target.getParentFile();
        if(!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory())
            throw new IOException("thumbnail storage");
        File temp=File.createTempFile("cover-",".tmp",directory);
        try {
            Files.write(temp.toPath(),bytes);
            Files.move(temp.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            CACHE.put(account+hash,image);
            INVALID.remove(account+hash);
        } finally { temp.delete(); }
    }

    static boolean available(Context c,String account,String hash,boolean known) {
        long size=file(c,account,hash).length();
        return size>=45 && size<=MAX && !INVALID.contains(account+hash)
                && (known || cached(c,account,hash)!=null);
    }

    static String custom(SharedPreferences p,Book b) {
        String id=CloudShelf.id(b.id);
        // The original read-only client stored only the rendered digest and the revision.
        if(p.contains("value:"+id)) return p.getString("value:"+id,"");
        return p.getLong("revision:"+id,0)>0 ? p.getString(b.id,"") : "";
    }

    static boolean canReset(Context c,Book b) {
        return !custom(index(c,DavAccount.get(c).id),b).isEmpty();
    }

    static void notifyShelf(Context c) {
        DavAccount.prefs(c).edit().putLong("refresh",SystemClock.elapsedRealtimeNanos()).apply();
    }

    static void edit(Context c,Book b,String account,byte[] png) throws IOException {
        String id=CloudShelf.id(b.id);
        if(!(b.kindle || b.cloud) || !GroupData.id(id)) throw new Dav.Problem("这本书暂不支持换封面");
        if(!account.equals(DavAccount.get(c).id)) throw new Dav.Problem("账号已切换，请重新打开书架");
        String value=png==null?"":digest(png);
        if(CloudShelf.visible(c,new Books(c).list()).stream().noneMatch(item->b.id.equals(item.id)))
            throw new Dav.Problem("这本书已移出书架");
        synchronized(CloudCovers.class) {
            if(png!=null) store(c,account,value,png,true);
            if(!account.equals(DavAccount.get(c).id)) throw new Dav.Problem("账号已切换，请重新打开书架");
            SharedPreferences p=index(c,account);
            String prior=custom(p,b);
            // Explicitly selecting the same picture can repair a missing cloud object.
            if(png!=null || !value.equals(prior)) {
                change(p,b,id,value);
                release(c,account,p,prior);
            }
        }
        notifyShelf(c);
        Sync.request(c);
    }

    static synchronized void forget(Context c,String account,String url,String id) throws IOException {
        SharedPreferences p=index(c,account);
        String old=p.getString("value:"+id,"");
        if(!p.edit().remove(url).remove("value:"+id).remove("original:"+id).remove("revision:"+id)
                .remove("pending:"+id).commit()) throw new IOException("无法清理封面");
        release(c,account,p,old);
        CACHE.remove("embedded:"+url);
    }

    // Called under the same lock as the ledger update. Two books may share one PNG.
    static void release(Context c,String account,SharedPreferences p,String old) {
        if(old.isEmpty()) return;
        File kept=durable(c,account,old);
        if(!kept.isFile() || p.getAll().containsValue(old)) return;
        kept.delete();
        CACHE.remove(account+old);
    }

    private static void change(SharedPreferences p,Book b,String id,String value) throws IOException {
        long rev=p.getLong("revision:"+id,0);
        if(rev>=Long.MAX_VALUE-1) throw new Dav.Problem("无法更新封面版本");
        String display=value.isEmpty()?p.getString("original:"+id,""):value;
        if(!p.edit().putLong("revision:"+id,rev+1).putString("value:"+id,value)
                .putString(b.id,display).putBoolean("pending:"+id,true).commit())
            throw new Dav.Problem("封面未能保存，请检查剩余空间");
    }

    // Claim pre-login edits for a single account, including when the library switch is off.
    static synchronized void adoptOffline(Context c) throws IOException {
        String account=DavAccount.get(c).id;
        SharedPreferences offline=index(c,""), p=index(c,account);
        if(account.isEmpty() || offline.getAll().isEmpty()) return;
        if(!account.equals(offline.getString("owner",account))) return;
        if(!offline.edit().putString("owner",account).commit()) throw new IOException("offline account");
        java.util.Set<String> migrated=new java.util.HashSet<>();
        for(Book b:new Books(c).list()) {
            String id=CloudShelf.id(b.id);
            if(!offline.getBoolean("pending:"+id,false)) continue;
            String value=custom(offline,b);
            if(!value.isEmpty() && migrated.add(value)) store(c,account,value,read(c,"",value),true);
            String prior=custom(p,b);
            if(!value.equals(prior)) {
                change(p,b,id,value);
                release(c,account,p,prior);
            }
        }
        if(offline.edit().clear().commit())
            for(String value:migrated) release(c,"",offline,value);
    }
}
