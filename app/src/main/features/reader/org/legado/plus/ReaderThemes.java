// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.view.View;
import android.content.Intent;
import java.util.function.Consumer;

/** A retained draft never holds a reference to the old activity or dialog. */
final class ReaderThemes implements ReaderThemePanel.Actions {
    private final Page page;
    private final Consumer<ReadingStyle> apply;
    private ReaderThemePanel panel;
    private ReaderThemePanel.State draft;
    private int width,height;
    // A live resize need not recreate the activity, even if the dialog
    // no longer fits. Rebind its draft after the host has its new bounds.
    private final Runnable refresh=()->{
        if(panel==null) return;
        pause();
        resume();
    };
    private final View.OnLayoutChangeListener resize=(view,l,t,r,b,ol,ot,or,ob)->{
        if(panel==null || r<=l || b<=t || width==r-l && height==b-t) return;
        view.removeCallbacks(refresh);
        view.post(refresh);
    };

    ReaderThemes(Page page,Consumer<ReadingStyle> apply) {
        this.page=page;
        this.apply=apply;
    }
    void open() {
        if(panel!=null || page.isFinishing() || page.isDestroyed()) return;
        View host=page.getWindow().getDecorView();
        width=host.getWidth();
        height=host.getHeight();
        host.addOnLayoutChangeListener(resize);
        panel=new ReaderThemePanel(page,this);
        panel.show(draft);
        if(pendingFont>=0) {
            panel.importedFont(pendingFont);
            pendingFont=-1;
        }
        draft=null;
    }
    ReaderThemePanel.State state() { return panel==null?draft:panel.state(); }
    void restore(ReaderThemePanel.State value) { draft=value; }
    void pause() {
        if(panel==null) return;
        ReaderThemePanel.State state=panel.state();
        close();
        draft=state;
    }
    void resume() { if(draft!=null) open(); }
    @Override public void close() {
        if(panel==null) {draft=null;return;}
        View host=page.getWindow().getDecorView();
        host.removeOnLayoutChangeListener(resize);
        host.removeCallbacks(refresh);
        panel.dismiss();
        panel=null;
        draft=null;
    }
    private static final int PICK_FONT=748;
    private boolean importing;
    private int pendingFont=-1;
    @Override public void importFont() {
        if(importing) { page.message("正在导入字体"); return; }
        // Some providers expose fonts as application/octet-stream.
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        try { page.startActivityForResult(intent,PICK_FONT); }
        catch(android.content.ActivityNotFoundException e) { page.message("请先安装系统文件选择器"); }
    }
    boolean result(int request,int result,Intent data) {
        if(request!=PICK_FONT) return false;
        if(result!=Page.RESULT_OK || data==null || data.getData()==null) return true;
        var uri=data.getData();
        importing=true;
        new Thread(()->{
            try {
                int id=LocalFonts.install(page.getApplicationContext(),uri);
                page.runOnUiThread(()->{
                    importing=false;
                    if(page.isFinishing() || page.isDestroyed()) return;
                    boolean supplement=LocalFonts.isSupplement(LocalFonts.name(page,id));
                    if(supplement) {
                        if(page instanceof BookActivity reader) reader.refreshColumnGlyphs();
                        page.message("已启用竖排生僻字补字，正文字体不变");
                    }
                    if(panel!=null) panel.importedFont(id);
                    else if(draft!=null) pendingFont=id;
                    else if(!supplement) page.message("字体已导入，可在正文字体中选择");
                });
            } catch(Exception invalid) {
                page.runOnUiThread(()->{
                    importing=false;
                    if(!page.isFinishing() && !page.isDestroyed())
                        page.message("无法导入，请选择 64 MiB 以内的有效字体文件");
                });
            }
        },"import-reader-font").start();
        return true;
    }
    @Override public void apply(ReadingStyle style) {
        if(!style.save(page)) {page.message("未能保存排版，请检查存储空间");return;}
        close();
        apply.accept(style);
    }
}
