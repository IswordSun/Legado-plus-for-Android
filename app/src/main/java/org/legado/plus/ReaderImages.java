// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.text.style.ReplacementSpan;
import android.text.Spannable;
import android.util.LruCache;
import android.widget.TextView;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/** Layout needs only dimensions. Decode visible pictures serially, with a per-reader memory budget. */
final class ReaderImages {
    private final ExecutorService queue=Executors.newSingleThreadExecutor();
    private final ExecutorService network=Executors.newSingleThreadExecutor();
    private java.util.concurrent.Future<?> current;
    private final int budget=(int)Math.min(18L<<20,Runtime.getRuntime().maxMemory()/10);
    private final LruCache<String,Bitmap> cache=new LruCache<String,Bitmap>(budget) {
        @Override protected int sizeOf(String path,Bitmap bitmap) {return bitmap.getAllocationByteCount();}
    };
    private final TextView prose;
    private volatile boolean closed;

    ReaderImages(TextView view) {prose=view;}
    float density() {return prose.getResources().getDisplayMetrics().density;}

    private String privatePath(String name) {
        if(name.isEmpty() || !new File(name).isAbsolute()) return "";
        try {
            File root=prose.getContext().getDataDir().getCanonicalFile();
            File file=new File(name).getCanonicalFile();
            return file.toPath().startsWith(root.toPath()) && file.isFile()?file.getPath():"";
        } catch(IOException invalid) { return ""; }
    }

    void cancelDownload() {
        if(current!=null) current.cancel(true);
        current=null;
    }

    void download(Runnable job) {
        cancelDownload();
        if(!closed) current=network.submit(job);
    }

    // A changed type size may require different image bounds. Read the
    // finished cache on the same queue, leaving the active transfer alone.
    void afterDownload(Runnable job) {
        if(!closed) network.execute(job);
    }

    void close() {
        cancelDownload();
        network.shutdownNow();
        closed=true;
        queue.shutdownNow();
        cache.evictAll();
    }

    final class Picture extends ReplacementSpan {
        private final String path,key;
        private final int width,height,lineWidth,lineHeight,sample;
        private final Bitmap.Config config;
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
        private final Rect bounds=new Rect();
        private boolean pending,failed;
        ReplacementSpan attached=this;

        Picture(JSONObject data,int available,int maxHeight,boolean full,boolean inline) {
            this(data.optString("file",""),available,maxHeight,full,inline);
        }

        Picture(String name,int available,int maxHeight,boolean full,boolean inline) {
            path=privatePath(name);
            BitmapFactory.Options info=new BitmapFactory.Options();
            info.inJustDecodeBounds=true;
            if(!path.isEmpty()) BitmapFactory.decodeFile(path,info);
            failed=info.outWidth<=0 || info.outHeight<=0;
            int w=failed?3:info.outWidth,h=failed?2:info.outHeight;
            double ratio=Math.min(available/(double)w,maxHeight/(double)h);
            if(inline) ratio=Math.min(1,ratio);
            width=Math.max(1,(int)Math.round(w*ratio));
            height=Math.max(1,(int)Math.round(h*ratio));
            lineWidth=inline?width:available;
            lineHeight=full?maxHeight:height;
            int step=1;
            while((long)(1+(w-1)/step)*(1+(h-1)/step)>budget/8 ||
                    w/step>4096 || h/step>4096 || (w/step>=2*width && h/step>=2*height)) step*=2;
            sample=step;
            // Preserve paint gradients and subpixel edges on fixed pages
            // when a full-color decode fits the same per-bitmap budget.
            long pixels=(long)(1+(w-1)/step)*(1+(h-1)/step);
            config=full && pixels<=budget/8?Bitmap.Config.ARGB_8888:Bitmap.Config.RGB_565;
            key=path+"#"+step;
        }

        @Override public int getSize(Paint paint,CharSequence text,int start,int end,Paint.FontMetricsInt fm) {
            if(fm!=null) {
                fm.top=fm.ascent=-lineHeight;
                fm.bottom=fm.descent=0;
            }
            return lineWidth;
        }

        @Override public void draw(Canvas canvas,CharSequence text,int start,int end,float x,int top,
                                   int y,int bottom,Paint style) {
            int left=Math.round(x)+(lineWidth-width)/2,up=y-lineHeight+(lineHeight-height)/2;
            bounds.set(left,up,left+width,up+height);
            if(canvas.quickReject(left,up,left+width,up+height,Canvas.EdgeType.AA)) return;
            Bitmap bitmap=cache.get(key);
            if(bitmap!=null) {
                canvas.drawBitmap(bitmap,null,bounds,paint);
                return;
            }
            paint.setColor(Page.SOFT);
            canvas.drawRect(bounds,paint);
            if(failed) {
                paint.setColor(Page.SUB);
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setTextSize(Math.min(style.getTextSize(),width/7f));
                canvas.drawText("图片不可用",bounds.centerX(),bounds.centerY(),paint);
            } else if(!pending && !closed) {
                pending=true;
                queue.execute(this::decode);
            }
        }

        private void decode() {
            boolean ok=cache.get(key)!=null;
            if(!ok && !closed) {
                BitmapFactory.Options options=new BitmapFactory.Options();
                options.inSampleSize=sample;
                options.inScaled=false;
                options.inPreferredConfig=config;
                try {
                    Bitmap image=BitmapFactory.decodeFile(path,options);
                    if(!closed && image!=null && image.getAllocationByteCount()<=budget/2) {
                        cache.put(key,image);
                        ok=true;
                    }
                } catch(OutOfMemoryError | RuntimeException badImage) {
                    // Keep text, footnotes and the other images usable on a damaged page.
                }
            }
            boolean success=ok;
            if(!closed) prose.post(()->{
                pending=false;
                failed=!success;
                // Selectable TextViews cache the display list of each DynamicLayout
                // block. Invalidate the affected text run, not just the view bounds.
                if (prose.getText() instanceof Spannable text) {
                    int start=text.getSpanStart(attached), end=text.getSpanEnd(attached);
                    if(start<0 || end<=start) return;
                    int flags=text.getSpanFlags(attached);
                    text.removeSpan(attached);
                    text.setSpan(attached,start,end,flags);
                }
                prose.invalidate();
            });
        }
    }
}
