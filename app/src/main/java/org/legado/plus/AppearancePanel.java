// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Dialog;
import android.view.Gravity;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import static org.legado.plus.Page.*;

/** Preview the same scene and palette used by the shelf without changing preferences. */
final class AppearancePanel {
    private final HomeActivity page;
    private final Dialog dialog;
    private final LinearLayout modes,swatches;
    private final FrameLayout sample;
    private AppAppearance draft;

    static void open(HomeActivity page) {new AppearancePanel(page);}

    private AppearancePanel(HomeActivity page) {
        this.page=page;
        draft=page.appearance;
        dialog=new Dialog(page,dialogTheme);
        ScrollView scroll=new ScrollView(page);
        LinearLayout body=page.column();
        int pad=page.dp(20);
        body.setPadding(pad,pad,pad,pad);
        scroll.addView(body);
        LinearLayout top=page.row();
        page.add(top,page.label("外观",22,INK,true),0,AUTO,1);
        top.addView(page.button("取消",false,dialog::dismiss));
        body.addView(top);
        page.gap(body,16);
        sample=new FrameLayout(page);
        sample.setClipToOutline(true);
        body.addView(sample,FULL,page.dp(132));
        modes=section(body,"显示模式");
        swatches=section(body,"主题配色");
        page.gap(body,18);
        TextView apply=page.button("应用",true,()->{
            dialog.dismiss();
            if(!draft.equals(page.appearance)) {
                draft.save(page);
                page.recreate();
            }
        });
        body.addView(apply,FULL,AUTO);
        refresh();
        dialog.setContentView(scroll);
        Window window=dialog.getWindow();
        window.setGravity(Gravity.BOTTOM);
        window.setBackgroundDrawable(page.fill(PAPER,22));
        dialog.show();
        window.setLayout(Math.min(page.dp(520),page.getResources().getDisplayMetrics().widthPixels),AUTO);
    }

    private LinearLayout section(LinearLayout parent,String name) {
        page.gap(parent,18);
        parent.addView(page.label(name,15,INK,true));
        page.gap(parent,8);
        LinearLayout row=page.row();
        parent.addView(row,FULL,AUTO);
        return row;
    }

    private void refresh() {
        sample.removeAllViews();
        sample.setBackground(page.fill(draft.soft(),16));
        sample.addView(Art.coast(page,draft),FULL,FULL);
        LinearLayout text=page.column();
        text.setPadding(page.dp(18),0,0,0);
        text.setGravity(Gravity.CENTER_VERTICAL);
        text.addView(page.line("我的书架",13,draft.accent(),true));
        page.gap(text,6);
        text.addView(page.line(draft.theme().title,23,draft.ink(),true));
        page.gap(text,9);
        TextView chip=page.line("继续阅读",12,draft.card(),true);
        chip.setPadding(page.dp(12),page.dp(6),page.dp(12),page.dp(6));
        chip.setBackground(page.fill(draft.accent(),18));
        text.addView(chip,AUTO,AUTO);
        sample.addView(text,FULL,FULL);
        sample.setImportantForAccessibility(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        modes.removeAllViews();
        for(var m:AppAppearance.Mode.values()) {
            if(m.ordinal()!=0) page.gap(modes,6);
            boolean active=m==draft.mode();
            TextView label=page.button(m.title,active,()->{
                draft=AppAppearance.resolve(page,draft.theme(),m);
                refresh();
            });
            label.setSelected(active);
            label.setPadding(page.dp(2),0,page.dp(2),0);
            label.setSingleLine();
            label.setAutoSizeTextTypeUniformWithConfiguration(11,15,1,android.util.TypedValue.COMPLEX_UNIT_SP);
            page.add(modes,label,0,page.dp(48),1);
        }
        swatches.removeAllViews();
        for(var theme:AppAppearance.Theme.values()) {
            if(theme.ordinal()!=0) page.gap(swatches,6);
            boolean active=theme==draft.theme();
            int color=AppAppearance.resolve(page,theme,page.appearance.mode()).accent();
            LinearLayout cell=page.column();
            cell.setGravity(Gravity.CENTER);
            var tile=page.fill(active?AppAppearance.mix(PAPER,color,.10f):SOFT,14);
            if(active) tile.setStroke(page.dp(1.5f),color);
            cell.setBackground(tile);
            TextView dot=page.line(active?"✓":"",15,WHITE,true);
            dot.setGravity(Gravity.CENTER);
            dot.setBackground(page.fill(color,20));
            cell.addView(dot,page.dp(28),page.dp(28));
            page.gap(cell,6);
            TextView name=page.line(theme.title,15,active?color:INK,true);
            name.setGravity(Gravity.CENTER);
            name.setAutoSizeTextTypeUniformWithConfiguration(12,15,1,android.util.TypedValue.COMPLEX_UNIT_SP);
            name.setPadding(page.dp(4),0,page.dp(4),0);
            cell.addView(name,FULL,page.dp(24));
            cell.setSelected(active);
            page.action(cell,theme.title,()->{
                draft=AppAppearance.resolve(page,theme,draft.mode());
                refresh();
            });
            page.add(swatches,cell,0,page.dp(84),1);
        }
    }
}
