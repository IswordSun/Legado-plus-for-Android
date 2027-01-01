// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** A missing opening page owns the empty viewport. A failed turn leaves the
 * current page and navigation usable. Neither case schedules a network retry. */
final class ReaderRecovery extends LinearLayout {
    private final Page host;
    private final Runnable tick=this::update;
    private TextView button;
    private String address,action;
    private boolean paused;

    ReaderRecovery(Page host) {
        super(host);
        this.host=host;
        setOrientation(VERTICAL);
        setVisibility(GONE);
    }

    void clear() {
        removeCallbacks(tick);
        button=null;
        address=null;
        removeAllViews();
        setVisibility(GONE);
    }

    void pause(boolean paused) {
        this.paused=paused;
        removeCallbacks(tick);
        if(!paused && button!=null) update();
    }

    private void update() {
        int wait=OnlineRequest.retrySeconds(host,address);
        button.setEnabled(wait==0);
        button.setText(address==null?"从章首读":wait==0?action:wait+" 秒后重试");
        button.setAlpha(wait==0?1:.65f);
        if(wait>0 && !paused) postDelayed(tick,1000);
    }

    void show(boolean opening,String url,String title,String reason,Runnable retry,Runnable saved,
              SourceSessions.LoginRequired login,Page.LoginAction actionAfterRecreation) {
        clear();
        address=url;
        action=login==null?"重试":"登录后继续";
        button=host.button(action,true,login==null?retry:()->{
            TextView original=button;
            host.loginThen(login,ok->{ if(ok && button==original) retry.run(); },actionAfterRecreation);
        });
        if(OnlineRequest.retrySeconds(host,address)>0) reason="书源限制了请求频率";
        boolean preview=Online.PREVIEW.equals(reason) && OnlineRequest.publicPage(url) && OnlineRequest.readerPage(url);
        if(preview) {
            reason="官网已限制本章的网页阅读范围。试读内容不会保存为完整章节。";
            action="查看原网页";
            button=host.button(action,true,()->{
                try {
                    host.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(url)).addCategory(android.content.Intent.CATEGORY_BROWSABLE));
                } catch(android.content.ActivityNotFoundException | SecurityException noBrowser) {
                    host.message("未找到可打开原网页的浏览器");
                }
            });
        }
        if(opening) {
            ScrollView frame=new ScrollView(host);
            frame.setFillViewport(true);
            LinearLayout col=host.column();
            col.setGravity(Gravity.CENTER_VERTICAL);
            int pad=Math.max(host.dp(26),(host.getResources().getDisplayMetrics().widthPixels-host.dp(440))/2);
            col.setPadding(pad,host.dp(24),pad,host.dp(32));
            col.addView(host.label(preview?"官网仅提供试读":saved==null?"目录读取失败":"章节暂时无法打开",15,Page.GREEN,true));
            host.gap(col,12);
            TextView headline=host.label(title,24,Page.INK,true);
            headline.setMaxLines(3);
            headline.setEllipsize(android.text.TextUtils.TruncateAt.END);
            col.addView(headline);
            host.gap(col,12);
            col.addView(host.label(reason,15,Page.SUB,false));
            host.gap(col,28);
            col.addView(button);
            if(preview) {
                host.gap(col,12);
                col.addView(host.button("重试",false,retry));
            }
            if(saved!=null) {
                host.gap(col,12);
                col.addView(host.button("查看已存章节",false,saved));
            }
            host.gap(col,8);
            TextView back=host.button("返回书架",false,host::finish);
            back.setBackground(null);
            col.addView(back);
            frame.addView(col,Page.FULL,Page.AUTO);
            addView(frame,Page.FULL,Page.FULL);
        } else {
            LinearLayout row=host.row(),copy=host.column();
            row.setPadding(host.dp(16),host.dp(8),host.dp(4),host.dp(8));
            row.setBackgroundColor(Page.SOFT);
            copy.addView(host.line(title,14,Page.INK,true));
            TextView detail=host.label(reason,13,Page.GREEN,false);
            detail.setMaxLines(2);
            detail.setEllipsize(android.text.TextUtils.TruncateAt.END);
            copy.addView(detail);
            host.add(row,copy,0,Page.AUTO,1);
            host.gap(row,6);
            button.setMinWidth(host.dp(64));
            row.addView(button,Page.AUTO,Page.AUTO);
            row.addView(host.button("收起",false,this::clear),Page.AUTO,Page.AUTO);
            addView(row,Page.FULL,Page.AUTO);
        }
        setLayoutParams(new LinearLayout.LayoutParams(Page.FULL,opening?0:Page.AUTO,opening?1:0));
        setVisibility(View.VISIBLE);
        update();
    }
}
