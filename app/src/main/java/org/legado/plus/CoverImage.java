// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.ExifInterface;
import android.net.Uri;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;

/** Converts an image selected by the user to the e-ink thumbnail in covers.rs. */
final class CoverImage {
    private static final int WIDTH=360, HEIGHT=540, MAX_PNG=208*1024;
    private static final int MAX_FILE=32*1024*1024, MAX_SIDE=32768;
    private static final long MAX_PIXELS=64_000_000L;
    private static final String TOO_LARGE="封面图片不能超过 32 MiB";
    private static final String INVALID="无法解码封面，请换一张图片";
    private static final String UNREADABLE="无法读取封面，请重新选择图片";

    static final class Problem extends IOException {
        private static final long serialVersionUID=1L;
        private Problem(String message) { super(message); }
    }

    private CoverImage() {}

    private static void check() throws Problem {
        if(Thread.currentThread().isInterrupted()) throw new Problem("已取消更换封面");
    }

    static byte[] prepare(Context c,Uri uri) throws IOException {
        if(uri==null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()))
            throw new Problem(UNREADABLE);
        check();
        // A provider may return a pipe, no length, or a different image if
        // reopened. Snapshot once in private storage before probing the bounds.
        File copy=File.createTempFile("picked-cover-",".tmp",c.getCacheDir());
        try {
            try(InputStream in=c.getContentResolver().openInputStream(uri);
                OutputStream out=new FileOutputStream(copy)) {
                if(in==null) throw new Problem(UNREADABLE);
                byte[] buffer=new byte[32*1024];
                int remaining=MAX_FILE;
                for(;;) {
                    check();
                    int count=in.read(buffer,0,Math.min(buffer.length,remaining+1));
                    if(count<0) break;
                    if(count==0) throw new Problem(UNREADABLE);
                    if(count>remaining) throw new Problem(TOO_LARGE);
                    out.write(buffer,0,count);
                    remaining-=count;
                }
            } catch(Problem e) { throw e; }
            catch(IOException | RuntimeException unreadable) { throw new Problem(UNREADABLE); }
            return decode(copy,false);
        } finally {
            copy.delete();
        }
    }

    // Internal publication covers and lab samples are files. Picker URIs always go through the provider.
    static byte[] prepare(File f) throws IOException {
        return decode(f,false);
    }

    static byte[] color(File f) throws IOException {
        return decode(f,true);
    }

    private static byte[] decode(File f,boolean color) throws IOException {
        check();
        if(f==null || !f.isFile() || f.length()==0) throw new Problem(UNREADABLE);
        if(f.length()>MAX_FILE) throw new Problem(TOO_LARGE);
        Bitmap image=null;
        try {
            BitmapFactory.Options opts=new BitmapFactory.Options();
            opts.inJustDecodeBounds=true;
            BitmapFactory.decodeFile(f.getPath(),opts);
            int w=opts.outWidth,h=opts.outHeight;
            if(!"image/jpeg".equals(opts.outMimeType) && !"image/png".equals(opts.outMimeType)
                    && !"image/webp".equals(opts.outMimeType))
                throw new Problem("请选择 JPEG、PNG 或 WebP 图片");
            if(w<2 || h<2) throw new Problem("封面的宽和高至少需要 2 像素");
            if(w>MAX_SIDE || h>MAX_SIDE || (long)w*h>MAX_PIXELS)
                throw new Problem("封面分辨率过高，请缩小图片后重试");
            int orientation=1;
            try {
                int value=new ExifInterface(f.getPath()).getAttributeInt(ExifInterface.TAG_ORIENTATION,1);
                if(value>=1 && value<=8) orientation=value;
            } catch(IOException ignored) { /* Some platform versions do not recognize WebP EXIF. */ }
            if(orientation>=5) { int old=w; w=h; h=old; }
            // Keep the sampled bitmap within twice the output dimensions.
            int sample=1;
            while(w>=2*WIDTH*sample || h>=2*HEIGHT*sample) sample*=2;
            opts.inJustDecodeBounds=false;
            opts.inScaled=false;
            opts.inSampleSize=sample;
            opts.inPreferredConfig=Bitmap.Config.ARGB_8888;
            check();
            image=BitmapFactory.decodeFile(f.getPath(),opts);
            if(image==null || (long)image.getWidth()*image.getHeight()>4L*WIDTH*HEIGHT)
                throw new Problem(INVALID);
            int sw=image.getWidth(),sh=image.getHeight();
            int[] pixels=new int[sw*sh];
            image.getPixels(pixels,0,sw,0,0,sw,sh);
            return encode(pixels,sw,sh,orientation,w,h,color);
        } catch(Problem e) { throw e; }
        catch(RuntimeException invalid) { throw new Problem(INVALID); }
        catch(OutOfMemoryError low) { throw new Problem("内存不足，请选择分辨率较低的封面"); }
        finally { if(image!=null) image.recycle(); }
    }

    // Use the original oriented dimensions for the aspect ratio, even when
    // native decoders round subsampled dimensions differently.
    private static byte[] encode(int[] pixels,int sw,int sh,int orientation,int w,int h,boolean color) throws IOException {
        int width,height;
        if(w*HEIGHT>=h*WIDTH) {
            width=Math.min(w,WIDTH);
            height=Math.max(2,h*width/w);
        } else {
            height=Math.min(h,HEIGHT);
            width=Math.max(2,w*height/h);
        }
        boolean swap=orientation>=5;
        boolean flipX=orientation==2 || orientation==3 || orientation==7 || orientation==8;
        boolean flipY=orientation==3 || orientation==4 || orientation==6 || orientation==7;
        ByteArrayOutputStream compressed=new ByteArrayOutputStream();
        try(DeflaterOutputStream zlib=new DeflaterOutputStream(compressed)) {
            byte[] row=new byte[width*(color?3:1)+1]; // PNG filter 0
            for(int y=0;y<height;y++) {
                check();
                int v=y*(swap?sw:sh)/height;
                for(int x=0;x<width;x++) {
                    int u=x*(swap?sh:sw)/width;
                    int i=swap?v:u, j=swap?u:v;
                    int argb=pixels[(flipY?sh-1-j:j)*sw+(flipX?sw-1-i:i)];
                    int alpha=argb>>>24;
                    if(color) {
                        for(int k=0;k<3;k++) {
                            int channel=(argb>>(16-8*k))&255;
                            row[3*x+1+k]=(byte)((channel*alpha+255*(255-alpha)+127)/255);
                        }
                        continue;
                    }
                    // Match stb's grayscale weights and Kindle's white alpha matte.
                    int gray=((argb>>16&255)*77+(argb>>8&255)*150+(argb&255)*29)>>8;
                    row[x+1]=(byte)((gray*alpha+255*(255-alpha)+127)/255);
                }
                zlib.write(row);
            }
        }
        ByteArrayOutputStream bytes=new ByteArrayOutputStream(compressed.size()+57);
        try(DataOutputStream png=new DataOutputStream(bytes)) {
            png.writeLong(0x89504e470d0a1a0aL);
            byte[] header=ByteBuffer.allocate(13).putInt(width).putInt(height).put((byte)8).array();
            if(color) header[9]=2; // 8-bit RGB locally, grayscale on the wire
            chunk(png,0x49484452,header);
            chunk(png,0x49444154,compressed.toByteArray()); // IDAT
            chunk(png,0x49454e44,new byte[0]); // IEND
        }
        if(bytes.size()>(color?3*MAX_PNG:MAX_PNG)) throw new Problem("封面缩略图过大");
        return bytes.toByteArray();
    }

    private static void chunk(DataOutputStream png,int type,byte[] data) throws IOException {
        byte[] label=ByteBuffer.allocate(4).putInt(type).array();
        CRC32 crc=new CRC32();
        crc.update(label);
        crc.update(data);
        png.writeInt(data.length);
        png.write(label);
        png.write(data);
        png.writeInt((int)crc.getValue());
    }
}
