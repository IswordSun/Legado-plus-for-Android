// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Dialog;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.BaseAdapter;
import android.widget.ListView;
import android.widget.TextView;
import java.util.List;
import java.util.function.Consumer;
import static org.legado.plus.Page.*;

/** Never join separate source ranges into one Kindle annotation. */
final class ReaderExcerptPicker {
    static void show(Page host,Dialog dialog,TxtPosition page,List<ReaderSlice.Excerpt> pieces,
                     boolean write,Consumer<ReaderSlice.Excerpt> save) {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        var body=host.column();
        body.setPadding(host.dp(18),host.dp(12),host.dp(18),host.dp(12));
        var head=host.row();
        host.add(head,host.line("选择摘录",20,INK,true),0,AUTO,1);
        head.addView(host.button("取消",false,dialog::dismiss));
        body.addView(head);
        host.gap(body,6);
        body.addView(host.label("已按正文范围分段。点选一段"+(write?"写笔记。":"划线。"),14,SUB,false));
        host.gap(body,12);
        var list=new ListView(host);
        list.setDivider(new android.graphics.drawable.ColorDrawable(0));
        list.setDividerHeight(host.dp(8));
        list.setAdapter(new BaseAdapter() {
            public int getCount() { return pieces.size(); }
            public ReaderSlice.Excerpt getItem(int i) { return pieces.get(i); }
            public long getItemId(int i) { return i; }
            public View getView(int i,View reusable,ViewGroup parent) {
                TextView label=(TextView)reusable;
                if(label==null) {
                    label=host.label("",16,INK,false);
                    label.setBackground(host.fill(SOFT,12));
                    label.setMinimumHeight(host.dp(52));
                    label.setPadding(host.dp(14),host.dp(12),host.dp(14),host.dp(12));
                    label.setMaxLines(4);
                    label.setEllipsize(android.text.TextUtils.TruncateAt.END);
                }
                var range=getItem(i);
                label.setText(page.body.substring(range.start(),range.end()));
                return label;
            }
        });
        list.setOnItemClickListener((v,row,i,id)->{
            var part=pieces.get(i);
            if(page.bytes(part.end())-page.bytes(part.start())>Marks.QUOTE_BYTES) {
                host.message("这段文字太长，请缩短选区后重试");
                return;
            }
            dialog.dismiss();
            save.accept(part);
        });
        host.add(body,list,FULL,AUTO,1);
        dialog.setContentView(body);
        Window window=dialog.getWindow();
        window.setGravity(Gravity.BOTTOM);
        window.setBackgroundDrawable(host.fill(PAPER,20));
        ReaderDisplay.show(dialog);
        window.setLayout(Math.min(host.dp(540),host.getWindow().getDecorView().getWidth()),AUTO);
    }
}
