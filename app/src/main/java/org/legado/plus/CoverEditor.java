// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.legado.plus.Books.Book;
import static org.legado.plus.Page.*;

/** The picker grants read access to a single file. Only the prepared thumbnail
 * survives rotation, and nothing is written until the user confirms. */
final class CoverEditor {
    private static final int PICK=42;
    private static final Handler MAIN=new Handler(Looper.getMainLooper());
    private static final ExecutorService IO=Executors.newSingleThreadExecutor();

    private static final class Session {
        final Context app;
        final Book book;
        final String account;
        HomeActivity active;
        Future<?> work;
        boolean saving,done,reset;
        String error="";
        byte[] png;
        Bitmap preview;

        Session(Context c,Book book) {
            app=c.getApplicationContext();
            this.book=book;
            account=DavAccount.get(app).id;
        }
        void refresh() { if(active!=null) active.shelfChanged(false); }

        void prepare(Uri uri) {
            if(work!=null) return;
            // Replace the last good preview only once the next file decodes.
            error="";
            work=IO.submit(()->{
                try {
                    byte[] bytes=CoverImage.prepare(app,uri);
                    Bitmap image=BitmapFactory.decodeByteArray(bytes,0,bytes.length);
                    if(image==null) throw new IOException();
                    MAIN.post(()->{
                        work=null;
                        png=bytes;
                        preview=image;
                        refresh();
                    });
                } catch(IOException | RuntimeException e) {
                    fail(e,"无法读取图片，请重新选择。");
                }
            });
            refresh();
        }
        void commit() {
            if(work!=null || (!reset && png==null)) return;
            error="";
            saving=true;
            byte[] change=reset?null:png;
            work=IO.submit(()->{
                try {
                    CloudCovers.edit(app,book,account,change);
                    MAIN.post(()->{
                        work=null;
                        saving=false;
                        done=true;
                        refresh();
                    });
                } catch(IOException | RuntimeException e) {
                    fail(e,"无法保存封面，请检查存储空间后重试。");
                }
            });
            refresh();
        }
        void fail(Exception e,String fallback) {
            String message=e instanceof Dav.Problem || e instanceof CoverImage.Problem?e.getMessage():fallback;
            MAIN.post(()->{
                work=null;
                saving=false;
                error=message;
                refresh();
            });
        }
    }

    private final HomeActivity p;
    private final Session state;
    private final int pad;
    CoverEditor(HomeActivity page,Book book) { this(page,new Session(page,book)); }
    private CoverEditor(HomeActivity page,Session session) {
        p=page;
        state=session;
        pad=p.dp(p.getResources().getConfiguration().screenWidthDp<360?14:20);
    }
    static CoverEditor restore(HomeActivity p,Books books,Bundle saved) {
        String id=saved.getString("coverBook");
        if(!DavAccount.get(p).id.equals(saved.getString("coverAccount"))) return null;
        Object retained=p.getLastNonConfigurationInstance();
        if(retained instanceof Session && ((Session)retained).book.id.equals(id))
            return new CoverEditor(p,(Session)retained);
        // The system may have reclaimed the app while the picker was open.
        // Never apply its result to a different book or store a URI in the Bundle.
        for(Book book:CloudShelf.visible(p,books.list()))
            if(book.id.equals(id) && (book.kindle || book.cloud)) return new CoverEditor(p,book);
        return null;
    }
    Object retain() { return state; }
    void save(Bundle out) {
        out.putString("coverBook",state.book.id);
        out.putString("coverAccount",state.account);
    }
    void pause() { state.active=null; }
    boolean close() {
        if(state.saving) return false;
        pause();
        if(state.work!=null) state.work.cancel(true);
        return true;
    }

    private void pick() {
        if(state.work!=null) return;
        Intent select=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("image/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(Intent.EXTRA_MIME_TYPES,new String[]{"image/jpeg","image/png","image/webp"});
        try { p.startActivityForResult(select,PICK); }
        catch(android.content.ActivityNotFoundException | SecurityException unavailable) {
            p.message("无法打开系统文件选择器");
        }
    }
    boolean result(int request,int result,Intent data) {
        if(request!=PICK) return false;
        if(result==Activity.RESULT_CANCELED) return true;
        Uri uri=data==null?null:data.getData();
        if(result!=Activity.RESULT_OK || uri==null || !"content".equals(uri.getScheme())) {
            state.error="无法读取图片，请重新选择。";
            state.refresh();
        } else state.prepare(uri);
        return true;
    }

    private TextView caption(String text,int size,int color,boolean bold) {
        TextView label=p.label(text,size,color,bold);
        label.setGravity(Gravity.CENTER);
        return label;
    }

    private LinearLayout thumbnail(boolean original,int width) {
        LinearLayout box=p.column();
        box.setGravity(Gravity.CENTER);
        View cover;
        if(original) cover=p.cover(state.book,false,true);
        else {
            ImageView image=new ImageView(p);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            image.setImageBitmap(state.preview);
            image.setBackground(p.fill(WHITE,4));
            image.setClipToOutline(true);
            image.setElevation(p.dp(2));
            cover=image;
        }
        box.addView(cover,width,Math.round(width*1.36f));
        p.gap(box,9);
        box.addView(caption(original?"当前封面":"新封面",13,original?SUB:GREEN,!original));
        return box;
    }

    private TextView button(String label,boolean primary,Runnable action) {
        TextView button=p.button(label,primary,action);
        if(state.work!=null) { button.setEnabled(false); button.setAlpha(.55f); }
        return button;
    }

    boolean show(LinearLayout root) {
        DavAccount account=DavAccount.get(p);
        if(!state.account.equals(account.id) || state.done) {
            pause();
            p.message(!state.account.equals(account.id)?"账号已更改，请重新选择书籍":
                    state.reset?"已恢复原封面":"已更换封面");
            return false;
        }
        state.active=p;
        root.removeAllViews();
        boolean preview=state.preview!=null;
        LinearLayout top=p.row();
        top.setPadding(pad-p.dp(10),0,pad,0);
        top.setMinimumHeight(p.dp(54));
        p.tool(top,"back","返回书架",p::onBackPressed);
        p.add(top,p.line("更换封面",21,INK,true),0,AUTO,1);
        if(preview) {
            TextView choose=p.line("重新选择",15,GREEN,true);
            choose.setMinHeight(p.dp(48));
            p.action(choose,null,this::pick);
            choose.setEnabled(state.work==null);
            top.addView(choose);
        }
        root.addView(top);
        p.rule(root);

        int w=p.getResources().getConfiguration().screenWidthDp;
        int h=p.getResources().getConfiguration().screenHeightDp;
        boolean wide=w>h && w>=440;
        ScrollView scroll=new ScrollView(p);
        scroll.setFillViewport(true);
        LinearLayout body=wide?p.row():p.column();
        body.setGravity(Gravity.CENTER);
        body.setPadding(pad,p.dp(wide?8:20),pad,p.dp(wide?8:20));
        scroll.addView(body,FULL,AUTO);
        p.add(root,scroll,FULL,0,1);
        LinearLayout panel=p.row();
        panel.setGravity(Gravity.CENTER);
        panel.setBackground(p.fill(SOFT,20));
        int spacing=p.dp(wide?8:20);
        panel.setPadding(0,spacing,0,spacing);
        int room=wide?p.dp(w*.49f)-pad:Math.min(p.dp(524),p.dp(w)-2*pad);
        int available=preview?(room-p.dp(48))/2:room-p.dp(32);
        int width=Math.min(available,p.dp(Math.min(202,h*(wide?.23f:.26f))));
        panel.addView(thumbnail(true,width));
        if(preview) {
            panel.addView(new Glyph(p,"next",GREEN,17),p.dp(26),p.dp(26));
            panel.addView(thumbnail(false,width));
        }
        body.addView(panel,room,AUTO);
        p.gap(body,wide?16:22);

        LinearLayout info=p.column();
        TextView title=caption(state.book.title,21,INK,true);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(title);
        if(!state.book.author.isEmpty()) {
            p.gap(info,5);
            TextView author=caption(state.book.author,14,SUB,false);
            author.setMaxLines(1);
            author.setEllipsize(TextUtils.TruncateAt.END);
            info.addView(author);
        }
        p.gap(info,wide?8:16);
        String hint=state.reset?"恢复后将移除自定义封面。":
                preview?"封面按灰度保存，原书保持不变。":"支持 JPEG、PNG、WebP，最大 32 MiB。";
        info.addView(caption(hint,14,SUB,false));
        p.gap(info,4);
        String sync=account.id.isEmpty() || !account.library?"封面暂存本机，开启书架同步后会上传。":
                account.auto?"封面更改将随书架自动同步。":"下次同步书架时会同步封面。";
        info.addView(caption(sync,14,SUB,false));
        if(wide) p.add(body,info,0,AUTO,1);
        else body.addView(info,room,AUTO);

        if(!state.error.isEmpty()) {
            String message=preview?state.error+"\n已保留上次预览，更改尚未保存。":state.error;
            TextView error=caption(message,14,0xffa5372e,false);
            error.setPadding(pad,p.dp(6),pad,p.dp(8));
            error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            root.addView(error);
        }
        p.rule(root);
        LinearLayout buttons=p.row();
        buttons.setPadding(pad,p.dp(10),pad,p.dp(12));
        if(state.work!=null) {
            buttons.addView(button(state.saving?"正在保存…":"正在读取图片…",true,state::commit),FULL,AUTO);
        } else if(preview || state.reset) {
            p.add(buttons,button("取消",false,p::onBackPressed),0,AUTO,1);
            p.gap(buttons,12);
            p.add(buttons,button(state.reset?"确认恢复":"保存封面",true,state::commit),0,AUTO,1.3f);
        } else {
            if(CloudCovers.canReset(p,state.book)) {
                p.add(buttons,button("恢复原封面",false,()->{ state.reset=true; state.error=""; state.refresh(); }),
                        0,AUTO,1);
                p.gap(buttons,12);
            }
            p.add(buttons,button("选择图片",true,this::pick),0,AUTO,1.1f);
        }
        root.addView(buttons,FULL,AUTO);
        return true;
    }
}
