// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.text.Layout;
import android.text.Spanned;
import android.text.style.ReplacementSpan;
import android.text.Spannable;
import android.util.LruCache;
import android.view.ViewTreeObserver;
import android.widget.TextView;
import java.io.File;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/** Layout needs only dimensions. Decode visible pictures serially, with a per-reader memory budget. */
final class ReaderImages {
    private final ExecutorService queue=Executors.newSingleThreadExecutor();
    private final ExecutorService network=Executors.newSingleThreadExecutor();
    private java.util.concurrent.Future<?> current;
    private final int budget=(int)Math.min(18L<<20,Runtime.getRuntime().maxMemory()/10);
    // Reserve half for active images. Old pages may only fill the other half.
    private final LruCache<String,Bitmap> cache=new LruCache<String,Bitmap>(budget/2) {
        @Override protected int sizeOf(String path,Bitmap bitmap) {return bitmap.getAllocationByteCount();}
    };
    private final TextView prose;
    private volatile boolean closed;
    private final Rect visible=new Rect();
    private final Set<Picture> active=new HashSet<>();
    private ReaderViewport viewport;
    private CharSequence previous;
    private int first,last;
    private final ViewTreeObserver.OnPreDrawListener refresh=this::beforeDraw;
    private boolean beforeDraw() {
        if(!closed && prose.isShown()) updateWindow();
        return true;
    }

    private final int[] nightInk;
    ReaderImages(TextView view) {
        prose=view;
        nightInk=Page.night?new int[256]:null;
        if(nightInk!=null) for(int i=0;i<256;i++)
            nightInk[i]=AppAppearance.mix(Page.INK,Page.PAPER,i/255f)&0xffffff;
    }
    float density() {return prose.getResources().getDisplayMetrics().density;}

    interface Illustrated { Picture picture(); }
    void watch(ReaderViewport scroll) {
        viewport=scroll;
        prose.getViewTreeObserver().addOnPreDrawListener(refresh);
    }
    void pictureChanged() { previous=null; }

    // At most one higher-resolution raster per viewport, independent of
    // how many intermediate factors a pinch reports. Keep the fitted page
    // resident for immediate reset. The detail bitmap shares the LRU half.
    void detail(Books books,Books.Book book,int chapter,PageSpread frame,boolean single,PageZoom zoom) {
        if(!book.fixed(chapter) || book.online!=null) return;
        double ratio=Math.min(2,Math.min(4096d/Math.max(frame.width,frame.height),
                Math.sqrt((budget/8d)/frame.width/frame.height)));
        if(ratio<=1.05 || closed) return;
        int w=(int)(frame.width*ratio),h=(int)(frame.height*ratio);
        if((w>h)!=(frame.width>frame.height)) return;
        queue.execute(()->{
            if(closed || viewport.zoom!=zoom) return;
            try {
                JSONObject doc=books.page(book,chapter,w,h,single);
                PageSpread sharp=new PageSpread(doc,chapter,book.count,book.linearCount,w,h);
                if(sharp.left!=frame.left || sharp.right!=frame.right || viewport.zoom!=zoom || closed) return;
                String path=privatePath(doc.optJSONArray("images").optJSONObject(0).optString("file"));
                if(path.isEmpty()) return;
                Bitmap image=cache.get(path);
                if(image==null) {
                    BitmapFactory.Options bounds=new BitmapFactory.Options();
                    bounds.inJustDecodeBounds=true;
                    BitmapFactory.decodeFile(path,bounds);
                    if(bounds.outWidth!=w || bounds.outHeight!=h) return;
                    cache.trimToSize(budget/2-w*h*4);
                    image=BitmapFactory.decodeFile(path);
                    if(image==null || image.getAllocationByteCount()>budget/2 || closed) return;
                    cache.put(path,image);
                }
                Bitmap result=image;
                prose.post(()->{
                    if(!closed && viewport.zoom==zoom) {
                        zoom.detail=result;
                        viewport.invalidate();
                    }
                });
            } catch(IOException | RuntimeException | OutOfMemoryError unavailable) {
                // The fitted page remains usable, including its links.
            }
        });
    }

    // Hardware display lists can record an entire paragraph or chapter. Canvas
    // clipping during ReplacementSpan.draw is NOT the reader's visible window.
    private void updateWindow() {
        Layout layout=prose.getLayout();
        if(layout==null || !(prose.getText() instanceof Spanned text)) return;
        int from,to;
        if(viewport.paginated()) {
            from=viewport.start();
            to=viewport.end();
        } else {
            if(!prose.getLocalVisibleRect(visible)) return;
            int y=prose.getTotalPaddingTop()-prose.getScrollY();
            from=layout.getLineStart(layout.getLineForVertical(visible.top-y));
            to=layout.getLineEnd(layout.getLineForVertical(visible.bottom-y-1));
        }
        if(text==previous && from==first && to==last) return;
        previous=text;
        first=from;
        last=to;
        Set<Picture> next=new HashSet<>();
        if(from<to && to<=text.length()) {
            for(Illustrated span:text.getSpans(from,to,Illustrated.class)) {
                Picture picture=span.picture();
                if(picture!=null && !picture.failed) next.add(picture);
            }
        }
        for(Picture old:active) if(!next.contains(old)) old.release();
        active.clear();
        active.addAll(next);
        // Estimate four bytes per pixel. Small icons need no further sampling.
        long total=0;
        for(Picture p:next) total+=p.pixels;
        long limit=budget/8;
        if(total>limit) limit/=next.size();
        for(Picture p:next) p.request(limit);
    }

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
        if(viewport!=null && prose.getViewTreeObserver().isAlive())
            prose.getViewTreeObserver().removeOnPreDrawListener(refresh);
        for(Picture p:active) p.release();
        active.clear();
        previous=null;
        queue.shutdownNow();
        cache.evictAll();
    }

    private enum InkMode { ORIGINAL, STRIP, GLYPH }

    private InkMode imageInk(JSONObject data,boolean vertical,boolean full) {
        if(!vertical || full || nightInk==null) return InkMode.ORIGINAL;
        if(data.optInt("glyphEm")>0) return InkMode.GLYPH;
        int width=data.optInt("widthEm");
        return width>0 && width<=4000?InkMode.STRIP:InkMode.ORIGINAL;
    }

    final class Picture extends ReplacementSpan implements Illustrated {
        final String path;
        private final InkMode inkMode;
        private final int width,height,lineWidth,lineHeight,sample;
        private final long pixels;
        private final Bitmap.Config config;
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
        private final Rect bounds=new Rect();
        private boolean failed;
        private Bitmap resident;
        private volatile int requested;
        ReplacementSpan attached=this;

        // A file can occur both as a glyph and as an illustration. Never modify
        // a shared cached image or run pixel conversion during draw.
        private String key(int step,Bitmap.Config format) {
            return path+"#"+step+"#"+format+"#"+inkMode;
        }

        private Bitmap readBitmap(int step) {
            BitmapFactory.Options options=new BitmapFactory.Options();
            options.inSampleSize=step;
            options.inPreferredConfig=config;
            options.inScaled=false;
            options.inMutable=inkMode!=InkMode.ORIGINAL && pixels<=131072;
            Bitmap image=BitmapFactory.decodeFile(path,options);
            if(image==null || !options.inMutable || !image.isMutable()) return image;
            int w=image.getWidth(),h=image.getHeight();
            // In addition to em-sized glyphs, some titles use a transparent
            // strip of calligraphy. Leave photos and ordinary plates alone.
            if((long)w*h>131072 || (inkMode==InkMode.STRIP && (!image.hasAlpha() || h<3*w))) return image;
            int[] colors=new int[w*h];
            image.getPixels(colors,0,w,0,0,w,h);
            int dark=0,clear=0,ink=0;
            for(int i=0;i<colors.length;i++) {
                int c=colors[i],alpha=c>>>24;
                if(alpha<32) { clear++; continue; }
                int r=(c>>16)&255,g=(c>>8)&255,b=c&255;
                int gray=(77*r+150*g+29*b+128)>>8;
                if(gray<160) ink++;
                // Retain saturated ink such as a red artist's seal.
                if(Math.max(r,Math.max(g,b))-Math.min(r,Math.min(g,b))>72) continue;
                if(gray<128) dark++;
                colors[i]=(alpha<<24)|nightInk[gray];
            }
            if(dark>0 && dark*3>=ink && (inkMode==InkMode.GLYPH || clear>=colors.length/5))
                image.setPixels(colors,0,w,0,0,w,h);
            return image;
        }

        // Called on the chapter worker only. Reuse the same bounded bitmap for
        // repeated edition seals instead of repainting a placeholder per occurrence.
        private boolean prepared;
        void prepareGlyph(Set<String> preparedPaths) {
            if(failed || closed || sample!=1 || pixels>96*96 ||
                    (preparedPaths.size()>=24 && !preparedPaths.contains(path))) return;
            preparedPaths.add(path);
            String key=key(1,config);
            resident=cache.get(key);
            if(resident==null) {
                try {
                    resident=readBitmap(1);
                    if(resident!=null) cache.put(key,resident);
                } catch(OutOfMemoryError | RuntimeException ignored) { return; }
            }
            if(resident!=null) {
                requested=1;
                prepared=true;
            }
        }

        private boolean vertical;
        boolean columnGlyph;
        Picture(JSONObject data,int available,int maxHeight,boolean full,boolean inline,boolean vertical,float em) {
            this(data.optString("file",""),available,maxHeight,full,inline,vertical,
                    vertical?Math.round(data.optInt("widthEm")*em/1000f):0,
                    vertical?Math.round(data.optInt("heightEm")*em/1000f):0,
                    imageInk(data,vertical,full));
            columnGlyph=vertical && inline && data.optInt("glyphEm")>0 &&
                    lineWidth<=em*1.6f && lineHeight<=em*1.6f;
        }

        Picture(String name,int available,int maxHeight,boolean full,boolean inline) {
            this(name,available,maxHeight,full,inline,false,0,0,InkMode.ORIGINAL);
        }

        private Picture(String name,int available,int maxHeight,boolean full,boolean inline,boolean rotate,
                        int requestedWidth,int requestedHeight,InkMode inkMode) {
            vertical=rotate;
            this.inkMode=inkMode;
            path=privatePath(name);
            // Repeated seals are measured both for pagination and display.
            // Only a full-resolution decode has the original dimensions.
            Bitmap original=rotate && inline?cache.get(key(1,Bitmap.Config.RGB_565)):null;
            int w,h;
            if(original!=null) {
                w=original.getWidth();
                h=original.getHeight();
            } else {
                BitmapFactory.Options info=new BitmapFactory.Options();
                info.inJustDecodeBounds=true;
                if(!path.isEmpty()) BitmapFactory.decodeFile(path,info);
                failed=info.outWidth<=0 || info.outHeight<=0;
                w=failed?3:info.outWidth;
                h=failed?2:info.outHeight;
            }
            // Measure the requested physical axes before rotating the layout.
            // An unspecified dimension follows the original aspect ratio.
            double requested=Double.POSITIVE_INFINITY;
            if(requestedWidth>0) requested=requestedWidth/(double)w;
            if(requestedHeight>0) requested=Math.min(requested,requestedHeight/(double)h);
            if(rotate) { int originalWidth=w;w=h;h=originalWidth; }
            double ratio=Math.min(available/(double)w,maxHeight/(double)h);
            if(requestedWidth>0 || requestedHeight>0) ratio=Math.min(requested,ratio);
            else if(inline) ratio=Math.min(1,ratio);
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
            pixels=(long)(1+(w-1)/step)*(1+(h-1)/step);
            config=full && pixels<=budget/8?Bitmap.Config.ARGB_8888:Bitmap.Config.RGB_565;
        }

        @Override public Picture picture() { return this; }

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
            if(columnGlyph) {
                // The canvas turns the baseline into the right-to-left column axis.
                // Use the same centre as a vertical text cell, even for narrow seals.
                up=y+Math.round((style.ascent()+style.descent()-height)/2f);
                if(bottom-top>=height) up=Math.max(top,Math.min(up,bottom-height));
            }
            bounds.set(left,up,left+width,up+height);
            if(canvas.quickReject(left,up,left+width,up+height,Canvas.EdgeType.AA)) return;
            Bitmap bitmap=resident;
            if(bitmap!=null) {
                if(vertical) {
                    int save=canvas.save();
                    float cx=bounds.exactCenterX(),cy=bounds.exactCenterY();
                    canvas.rotate(-90,cx,cy);
                    canvas.drawBitmap(bitmap,null,new android.graphics.RectF(
                            cx-height/2f,cy-width/2f,cx+height/2f,cy+width/2f),paint);
                    canvas.restoreToCount(save);
                } else canvas.drawBitmap(bitmap,null,bounds,paint);
                return;
            }
            paint.setColor(Page.SOFT);
            canvas.drawRect(bounds,paint);
            if(failed) {
                paint.setColor(Page.SUB);
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setTextSize(Math.min(style.getTextSize(),width/7f));
                canvas.drawText("图片不可用",bounds.centerX(),bounds.centerY(),paint);
            }
        }

        private void release() {
            if(prepared) return;
            requested=0;
            resident=null;
        }

        private void request(long limit) {
            if(prepared) return;
            int step=sample;
            long count=pixels;
            while(count>limit && step<32768) {
                step*=2;
                count=(count+3)/4;
            }
            if(requested==step || closed) return;
            requested=step;
            int target=step;
            queue.execute(()->decode(target));
        }

        private void decode(int step) {
            if(closed || requested!=step) return;
            String key=key(step,config);
            Bitmap result=cache.get(key);
            if(result==null) {
                try {
                    Bitmap image=readBitmap(step);
                    if(!closed && requested==step && image!=null && image.getAllocationByteCount()<=budget/2) {
                        cache.put(key,image);
                        result=image;
                    }
                } catch(OutOfMemoryError | RuntimeException badImage) {
                    // Keep text, footnotes and the other images usable on a damaged page.
                }
            }
            Bitmap decoded=result;
            if(!closed) prose.post(()->{
                if(closed || requested!=step || decoded==resident && decoded!=null) return;
                if(decoded!=null) resident=decoded;
                failed=resident==null;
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
