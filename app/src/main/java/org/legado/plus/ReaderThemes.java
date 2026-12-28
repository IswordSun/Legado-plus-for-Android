// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.view.View;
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
    @Override public void apply(ReadingStyle style) {
        if(!style.save(page)) {page.message("未能保存排版，请检查存储空间");return;}
        close();
        apply.accept(style);
    }
}
