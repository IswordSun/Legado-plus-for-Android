// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextClock;
import android.widget.TextView;
import static android.view.View.*;
import static org.legado.plus.Page.*;

/** Overlay controls keep the exact same viewport and page breaks while open. */
final class ReaderMenu {
    final LinearLayout bottom,navigation;
    private final LinearLayout header,dock;
    private final FrameLayout overlay;
    private final ReaderViewport viewport;
    private final LinearLayout top;
    final TextView chapter,progress,count,previous,next,script,restore;
    final ImageView bookmark,notes,download;
    final View toc,find,typography,device,reviews,zoom,pages;
    private final TextView zoomLabel;
    private final TextClock time;
    private final Page host;
    private boolean photo,visible,searching,viewportImage;

    ReaderMenu(Page host,FrameLayout stage,ReaderViewport viewport,Books.Book book) {
        boolean online=book.online!=null;
        this.host=host;
        this.viewport=viewport;
        chapter=host.line("",12,SUB,false);
        chapter.setPadding(host.dp(20),0,host.dp(20),0);
        stage.addView(chapter,new FrameLayout.LayoutParams(FULL,host.dp(ReadingStyle.HEADER),Gravity.TOP));
        time=new TextClock(host);
        time.setFormat12Hour("HH:mm");
        time.setFormat24Hour("HH:mm");
        time.setTextSize(12);
        time.setTextColor(SUB);
        time.setGravity(Gravity.CENTER_VERTICAL);
        time.setPadding(host.dp(20),0,0,0);
        stage.addView(time,new FrameLayout.LayoutParams(AUTO,host.dp(ReadingStyle.FOOTER),Gravity.BOTTOM|Gravity.START));
        progress=host.line("",12,SUB,false);
        progress.setGravity(Gravity.CENTER);
        progress.setPadding(host.dp(10),0,host.dp(10),0);
        progress.setMinWidth(host.dp(82));
        FrameLayout.LayoutParams info=new FrameLayout.LayoutParams(AUTO,host.dp(ReadingStyle.FOOTER),Gravity.BOTTOM|Gravity.END);
        info.setMargins(0,0,host.dp(9),0);
        stage.addView(progress,info);

        // The menu occupies its own layer. Toggling it cannot resize the text or
        // send the dismiss tap through to a link or the selectable TextView.
        overlay=new FrameLayout(host);
        overlay.setOnClickListener(v->show(false));
        overlay.setContentDescription("收起阅读菜单");
        stage.addView(overlay,FULL,FULL);
        header=host.row();
        header.setBackgroundColor(PAPER);
        header.setPadding(host.dp(12),host.dp(2),host.dp(8),host.dp(2));
        header.setClickable(true);
        TextView leave=host.button(host.getIntent().getBooleanExtra("fromCatalog",false)?"返回":"书架",false,host::finish);
        leave.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_back,0,0,0);
        leave.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(INK));
        leave.setMinHeight(0);
        leave.setPadding(host.dp(4),0,host.dp(14),0);
        header.addView(leave,AUTO,host.dp(36));
        host.add(header,new View(host),0,1,1);
        bookmark=icon(R.drawable.ic_reader_bookmark,"添加书签");
        notes=icon(R.drawable.ic_reader_notes,"书签与笔记");
        script=host.line("简",16,INK,true);
        script.setGravity(Gravity.CENTER);
        header.addView(script,host.dp(42),host.dp(46));
        restore=online?host.line("补图",14,GREEN,true):null;
        if(online) {
            restore.setGravity(Gravity.CENTER);
            restore.setVisibility(GONE);
            header.addView(restore,host.dp(44),host.dp(46));
        }
        download=icon(R.drawable.ic_cloud_download,"离线下载");
        top=host.column();
        top.addView(header,FULL,AUTO);
        host.rule(top);
        overlay.addView(top,new FrameLayout.LayoutParams(FULL,AUTO,Gravity.TOP));

        bottom=host.column();
        bottom.setBackgroundColor(PAPER);
        bottom.setClickable(true);
        host.rule(bottom);
        navigation=host.row();
        previous=navigation(navigation,"上一章",1);
        count=navigation(navigation,"",1.7f);
        next=navigation(navigation,"下一章",1);
        bottom.addView(navigation,FULL,AUTO);
        dock=host.row();
        dock.setBackground(host.fill(SOFT,15));
        android.graphics.drawable.GradientDrawable divider=host.fill(Page.LINE,0);
        divider.setSize(Math.max(1,host.dp(.6f)),1);
        dock.setDividerDrawable(divider);
        dock.setDividerPadding(host.dp(22));
        dock.setShowDividers(LinearLayout.SHOW_DIVIDER_MIDDLE);
        toc=item("目录",R.drawable.ic_reader_toc);
        find=item("查找",R.drawable.ic_search);
        pages=book.sheets()?item("页面",R.drawable.ic_tune):null;
        reviews=online?item("评论",R.drawable.ic_reader_reviews):null;
        if(reviews!=null) reviews.setVisibility(GONE);
        typography=item("排版",R.drawable.ic_reader_typography);
        zoomLabel=host.line("放大",13,INK,false);
        zoom=item(zoomLabel,R.drawable.ic_reader_zoom);
        zoom.setVisibility(GONE);
        device=item("设备",R.drawable.ic_reader_device);
        LinearLayout.LayoutParams dockLayout=new LinearLayout.LayoutParams(FULL,AUTO);
        dockLayout.setMargins(host.dp(14),host.dp(9),host.dp(14),host.dp(9));
        bottom.addView(dock,dockLayout);
        overlay.addView(bottom,new FrameLayout.LayoutParams(FULL,AUTO,Gravity.BOTTOM));
        show(false);
    }

    private TextView navigation(LinearLayout parent,String text,float weight) {
        TextView label=host.line(text,14,text.isEmpty()?SUB:GREEN,false);
        label.setGravity(Gravity.CENTER);
        label.setAutoSizeTextTypeUniformWithConfiguration(10,14,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        host.add(parent,label,0,host.dp(46),weight);
        return label;
    }

    private ImageView icon(int image,String name) {
        ImageView button=new ImageView(host);
        button.setImageResource(image);
        button.setImageTintList(android.content.res.ColorStateList.valueOf(INK));
        button.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        button.setContentDescription(name);
        header.addView(button,host.dp(44),host.dp(46));
        return button;
    }

    private View item(String name,int image) {
        return item(host.line(name,13,INK,false),image);
    }

    private View item(TextView label,int image) {
        // Center icon and label as one group, retaining the whole cell as the tap target.
        LinearLayout cell=host.column();
        cell.setGravity(Gravity.CENTER);
        cell.setMinimumHeight(host.dp(72));
        cell.setPadding(0,host.dp(16),0,host.dp(13));
        ImageView glyph=new ImageView(host);
        glyph.setImageResource(image);
        glyph.setImageTintList(android.content.res.ColorStateList.valueOf(INK));
        glyph.setScaleType(ImageView.ScaleType.FIT_CENTER);
        glyph.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        cell.addView(glyph,host.dp(22),host.dp(22));
        label.setGravity(Gravity.CENTER);
        label.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        cell.addView(label,FULL,AUTO);
        host.add(dock,cell,0,FULL,1);
        return cell;
    }

    void marked(boolean marked) {
        bookmark.setImageResource(marked?R.drawable.ic_reader_marked:R.drawable.ic_reader_bookmark);
        bookmark.setContentDescription(marked?"移除书签":"添加书签");
    }
    void zoomed(boolean enlarged) {
        String name=enlarged?"还原":"放大";
        if(name.equals(zoom.getContentDescription())) return;
        zoom.setContentDescription(name);
        zoomLabel.setText(name);
    }
    void content(String name,boolean picture,boolean simplified,boolean viewportImage) {
        photo=picture;
        this.viewportImage=viewportImage;
        chapter.setText(name);
        script.setVisibility(picture?GONE:VISIBLE);
        script.setText(simplified?"原":"简");
        script.setContentDescription(simplified?"显示原文":"转为简体");
        progress.setBackground(picture?host.fill((WHITE&0xffffff)|0xdd000000,12):null);
        progress.setTextColor(picture?INK:SUB);
        show(visible);
    }
    void searching(boolean active) { searching=active; show(visible); }
    boolean visible() { return visible; }
    void show(boolean open) {
        visible=open;
        overlay.setVisibility(open?VISIBLE:INVISIBLE);
        bottom.setVisibility(searching?INVISIBLE:VISIBLE);
        chapter.setVisibility(open || photo?INVISIBLE:VISIBLE);
        time.setVisibility(open || photo?INVISIBLE:VISIBLE);
        progress.setVisibility(open || viewportImage?INVISIBLE:VISIBLE);
        viewport.cover(open?top:null,open && !searching?bottom:null);
    }
}
