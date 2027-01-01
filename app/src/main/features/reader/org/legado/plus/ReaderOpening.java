// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.animation.ValueAnimator;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.concurrent.Executor;
import static org.legado.plus.Page.*;

/** A read-only preview. Only BookActivity's real page can commit a position. */
final class ReaderOpening extends LinearLayout {
    private final TextView excerpt, status;
    private final boolean simplified, animate;
    private final String id;
    final long started;
    // Carry at most a few lines through the activity switch. Never put book
    // text in an Intent, saved state, preferences or the task's history.
    private record Sample(long start,String id,int chapter,int offset,CharSequence text) {}
    private static WeakReference<Sample> pending=new WeakReference<>(null);
    private Sample sample;
    private volatile boolean closed;

    ReaderOpening(Page host,Books.Book book,long start,boolean shelf) {
        super(host);
        id=book.id;
        started=start;
        var settings=host.getSharedPreferences("reader-device",0);
        simplified=settings.getBoolean("simplified",false);
        setOrientation(VERTICAL);
        setClickable(true);
        setBackgroundColor(PAPER);
        setPadding(host.dp(22),host.dp(32),host.dp(22),host.dp(16));
        LinearLayout head=host.row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        Glyph icon=new Glyph(host,"read",GREEN,24);
        head.addView(icon,host.dp(28),host.dp(30));
        status=host.line(book.cloud?"正在读取云端书籍…":book.online!=null?"正在读取章节…":"正在打开书籍…",14,GREEN,false);
        status.setPadding(host.dp(9),0,0,0);
        status.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        head.addView(status,FULL,AUTO);
        addView(head,FULL,AUTO);
        TextView title=host.label(book.title,23,INK,true);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setPadding(0,host.dp(16),0,host.dp(24));
        addView(title,FULL,AUTO);
        ReadingStyle style=ReadingStyle.load(host);
        excerpt=host.label("",style.size(),INK,false);
        excerpt.setGravity(Gravity.TOP);
        ProseAlignment.apply(excerpt,true);
        excerpt.setMaxLines(9);
        excerpt.setLineSpacing(host.dp(style.line()),1);
        excerpt.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(excerpt,FULL,AUTO);
        if(shelf && settings.getBoolean(ReaderDisplay.ENABLED,false))
            ReaderDisplay.apply(this,ReaderDisplay.level(settings));
        animate=settings.getBoolean("animate",true) && ValueAnimator.areAnimatorsEnabled();
        if(animate) {
            long elapsed=Math.max(0,SystemClock.uptimeMillis()-start);
            if(elapsed<220) {
                icon.setScaleX(.2f+.8f*elapsed/220f);
                icon.animate().scaleX(1).setDuration(220-elapsed).start();
            }
        }
    }

    static ReaderOpening show(Page page,android.view.View root,Books.Book book,long start) {
        ReaderOpening request=new ReaderOpening(page,book,start,true);
        request.setPadding(request.getPaddingLeft()+root.getPaddingLeft(),request.getPaddingTop()+root.getPaddingTop(),
                request.getPaddingRight()+root.getPaddingRight(),request.getPaddingBottom()+root.getPaddingBottom());
        page.addContentView(request,new ViewGroup.LayoutParams(FULL,FULL));
        request.enter(request);
        return request;
    }

    void enter(android.view.View sheet) {
        if(!animate) return;
        long remaining=180-(SystemClock.uptimeMillis()-started);
        if(remaining<=0) return;
        float fraction=remaining/180f;
        sheet.setTranslationY(14*getResources().getDisplayMetrics().density*fraction);
        sheet.setScaleX(1-.035f*fraction);
        sheet.setScaleY(1-.035f*fraction);
        sheet.animate().translationY(0).scaleX(1).scaleY(1).setDuration(remaining).start();
    }

    void preload(Executor io,Books books,Books.Book book,int selected,int offset) {
        if(book.cloud) return;
        status.setText("正在核对阅读进度…");
        int chapter=selected<0?book.chapter:selected;
        if(chapter<0 || chapter>=book.linearCount || book.fixed(chapter)) return;
        io.execute(()->{
            if(closed) return;
            try {
                // Take the excerpt and the face from one local snapshot. A
                // missing cached font must never flash private-use characters.
                var doc=books.openingPage(book,chapter);
                String raw=new ProgressPreview(books,book).opening(chapter,offset,doc);
                if(raw.isEmpty() || closed) return;
                OnlineFont font=book.online==null?null:
                        OnlineFont.prepare(getContext(),doc,ReadingStyle.load(getContext()));
                CharSequence text=convert(raw,font);
                post(()->{
                    if(getParent()==null) return;
                    sample=new Sample(started,id,chapter,offset,text);
                    excerpt.setText(text);
                    status.setText("本地预览 · 正在核对进度…");
                });
            } catch(IOException | RuntimeException ignored) {
                // Missing or incomplete cache. Let the reader own any retry.
            }
        });
    }

    void launch(Page page,String book,int chapter) {
        pending=new WeakReference<>(sample);
        page.startActivity(new android.content.Intent(page,BookActivity.class).putExtra("book",book)
                .putExtra("fromCatalog",page instanceof CatalogActivity)
                .putExtra("startChapter",chapter).putExtra("openingTime",started),
                android.app.ActivityOptions.makeCustomAnimation(page,0,0).toBundle());
    }

    void resume(int chapter,int offset) {
        Sample last=pending.get();
        pending.clear();
        if(last!=null && last.start==started && id.equals(last.id) &&
                last.chapter==chapter && last.offset==offset) excerpt.setText(last.text);
    }

    CharSequence convert(String text,OnlineFont font) throws IOException {
        String value=simplified && !text.isEmpty()?Lexicon.readerText(getContext(),text):text;
        return font==null?value:font.display(value);
    }

    void remotePosition() {
        excerpt.setText("");
        status.setText("正在读取云端进度对应的章节…");
    }

    void showText(CharSequence text) {
        status.setText("正在排版…");
        excerpt.setText(text);
    }

    void close() {
        closed=true;
        animate().cancel();
        if(getParent() instanceof ViewGroup group) group.removeView(this);
        sample=null;
    }
}
