// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Dialog;
import android.content.SharedPreferences;
import android.text.InputType;
import android.view.Gravity;
import android.view.Window;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import java.util.function.IntConsumer;
import static org.legado.plus.Page.*;

/** Page numbers are one-based in the UI. Display choices stay local to this book. */
final class SheetPanel {
    private final Page host;
    private final SharedPreferences prefs;
    private Dialog dialog;

    SheetPanel(Page host,SharedPreferences prefs) {
        this.host=host;
        this.prefs=prefs;
    }

    void close() { if(dialog!=null) dialog.dismiss(); }

    private Switch option(LinearLayout panel,String label,String key) {
        host.rule(panel);
        Switch view=new Switch(host);
        view.setText(label);
        view.setTextColor(INK);
        view.setTextSize(16);
        view.setChecked(prefs.getBoolean(key,false));
        panel.addView(view,FULL,host.dp(52));
        return view;
    }

    void show(Books.Book book,int index,IntConsumer apply) {
        if(dialog!=null) return;
        dialog=new Dialog(host);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        ScrollView scroll=new ScrollView(host);
        LinearLayout panel=host.column(),row=host.row(),buttons=host.row();
        scroll.addView(panel);
        panel.setPadding(host.dp(22),host.dp(20),host.dp(22),host.dp(18));
        panel.addView(host.line("页面显示",20,INK,true));
        host.gap(panel,12);
        panel.addView(row);
        host.add(row,host.line("跳转到",16,INK,false),0,AUTO,1);
        EditText number=new EditText(host);
        number.setInputType(InputType.TYPE_CLASS_NUMBER);
        number.setContentDescription("页码");
        number.setText(Integer.toString(index+1));
        number.setSelectAllOnFocus(true);
        number.setGravity(Gravity.CENTER);
        number.setTextSize(17);
        number.setTextColor(INK);
        number.setBackground(host.fill(SOFT,12));
        row.addView(number,host.dp(94),host.dp(46));
        host.add(row,host.line("  / "+book.linearCount+" 页",16,SUB,false),AUTO,AUTO,0);
        host.gap(panel,12);
        Switch fit=option(panel,"适合宽度","fit:"+book.id);
        Switch crop=option(panel,"裁剪白边","crop:"+book.id);
        host.gap(panel,12);
        panel.addView(buttons);
        host.add(buttons,host.button("取消",false,this::close),0,AUTO,1);
        buttons.addView(new android.view.View(host),host.dp(12),1);
        host.add(buttons,host.button("应用",true,()->{
            int page;
            try { page=Integer.parseInt(number.getText().toString()); }
            catch(NumberFormatException invalid) { page=0; }
            if(page<1 || page>book.linearCount) {
                number.setError("请输入 1 到 "+book.linearCount+" 的页码");
                number.requestFocus();
                number.selectAll();
                return;
            }
            prefs.edit().putBoolean("fit:"+book.id,fit.isChecked())
                    .putBoolean("crop:"+book.id,crop.isChecked()).apply();
            close();
            apply.accept(page-1);
        }),0,AUTO,1);
        dialog.setContentView(scroll);
        dialog.setOnDismissListener(d->dialog=null);
        Window window=dialog.getWindow();
        window.setGravity(Gravity.BOTTOM);
        window.setBackgroundDrawable(host.fill(PAPER,22));
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        ReaderDisplay.show(dialog);
        window.setLayout(Math.min(host.dp(540),host.getResources().getDisplayMetrics().widthPixels),AUTO);
    }
}
