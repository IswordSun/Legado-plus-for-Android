// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.text.Html;
import android.text.method.LinkMovementMethod;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import static org.legado.plus.Page.*;

/** Keep the author roles and local portraits identical in About and Online update. */
final class AppCredits {
    private static final String PROJECT = "https://github.com/IswordSun/Legado-plus-for-Android";

    private static TextView link(Page page,String text,String url) {
        TextView view=page.label(text,14,GREEN,false);
        view.setGravity(android.view.Gravity.CENTER_VERTICAL);
        view.setMinimumHeight(page.dp(48));
        view.setOnClickListener(v -> {
            try {
                page.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse(url)));
            } catch (android.content.ActivityNotFoundException e) {
                new AlertDialog.Builder(page).setMessage(url).setPositiveButton("关闭",null).show();
            }
        });
        return view;
    }

    static LinearLayout header(Page page) {
        LinearLayout section=page.column(), title=page.row(), names=page.column();
        ImageView icon=new ImageView(page);
        icon.setImageDrawable(page.getApplicationInfo().loadIcon(page.getPackageManager()));
        title.addView(icon,page.dp(56),page.dp(56));
        page.gap(title,14);
        names.addView(page.label("开源阅读plus",22,INK,true));
        page.gap(names,3);
        names.addView(page.label("Legado plus for Android",14,SUB,false));
        page.add(title,names,0,AUTO,1);
        section.addView(title,FULL,AUTO);
        page.gap(section,18);
        author(page,section,"本版开发者",R.drawable.developer_avatar,"Isword先生");
        page.gap(section,8);
        author(page,section,"LegadoBox 原作者",R.drawable.hide_on_bed_avatar,"Hide On Bed");
        page.gap(section,12);
        page.rule(section);
        section.addView(link(page,PROJECT.substring("https://".length()),PROJECT),FULL,AUTO);
        section.addView(link(page,"查看或反馈问题  ›",PROJECT+"/issues"),FULL,AUTO);
        return section;
    }

    private static void author(Page page,LinearLayout parent,String role,int portrait,String name) {
        LinearLayout line=page.row();
        page.add(line,page.label(role,13,SUB,false),0,AUTO,1.25f);
        page.gap(line,6);
        ImageView photo=new ImageView(page);
        photo.setImageResource(portrait);
        photo.setScaleType(ImageView.ScaleType.CENTER_CROP);
        photo.setBackground(page.fill(WHITE,12));
        photo.setClipToOutline(true);
        line.addView(photo,page.dp(24),page.dp(24));
        page.gap(line,8);
        page.add(line,page.label(name,15,GREEN,true),0,AUTO,1);
        parent.addView(line,FULL,AUTO);
    }

    static void about(Page page) {
        ScrollView scroll=new ScrollView(page);
        LinearLayout body=page.column();
        int pad=page.dp(20);
        body.setPadding(pad,pad,pad,0);
        body.addView(header(page),FULL,AUTO);
        page.gap(body,18);
        page.rule(body);
        page.gap(body,16);
        body.addView(page.label("上游项目  LegadoBox · @jun3chou",15,INK,true));
        TextView link=page.label("",14,GREEN,false);
        link.setMovementMethod(LinkMovementMethod.getInstance());
        link.setLinkTextColor(GREEN);
        link.setText(Html.fromHtml("<a href=\"https://github.com/jun3chou/LegadoBox\">查看 LegadoBox 源码</a>",
                Html.FROM_HTML_MODE_COMPACT));
        link.setMinimumHeight(page.dp(44));
        body.addView(link,FULL,AUTO);
        TextView note=page.label("TXT 导入与局域网发现参考了原作者及贡献者的实现。扫码使用 ZXing Core。"
            +"\n\n可通过 WebDAV 与 Kindle 共享书架和阅读记录。网页登录由独立的书源助手处理。",14,INK,false);
        note.setLineSpacing(page.dp(3),1);
        body.addView(note);
        page.gap(body,16);
        body.addView(page.label("v"+AppUpdate.current(page)+"  ·  AGPL-3.0-only",13,SUB,false));
        scroll.addView(body,FULL,AUTO);
        new AlertDialog.Builder(page).setView(scroll).setPositiveButton("关闭",null).show();
    }
}
