// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.view.View;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.widget.LinearLayout;
import android.widget.TextView;
import static org.legado.plus.Page.*;

/** Only app-initiated homepage and search GETs can be retried. Never reload an arbitrary page. */
final class CatalogNavigation {
    final TextView status;
    private final WebView browser;
    private final TextView retry;
    private final String origin;
    private String pageUrl, requested;
    private boolean failed;
    private final Runnable slow=this::waiting;

    CatalogNavigation(CatalogActivity page, LinearLayout body, WebView browser, String origin) {
        this.browser=browser;
        this.origin=origin;
        LinearLayout row=page.row();
        row.setPadding(page.dp(16),0,page.dp(12),page.dp(8));
        status=page.line(origin,13,SUB,false);
        page.add(row,status,0,AUTO,1);
        retry=page.button("重试",false,this::recover);
        retry.setVisibility(View.GONE);
        row.addView(retry);
        body.addView(row);
    }

    void open(String url) {
        if(url.equals(requested) && !failed) return;
        reset();
        pageUrl=requested=url;
        status.setText(searching()?"正在搜索…":"正在打开站点…");
        status.postDelayed(slow,8000);
        browser.loadUrl(url);
    }

    private boolean searching() { return !(origin+"/").equals(requested); }

    private void waiting() {
        if(requested==null || failed) return;
        status.setText(searching()?"搜索较慢，仍在等待响应":"站点响应较慢，请稍候");
        retry.setText("停止等待");
        retry.setVisibility(View.VISIBLE);
    }

    private void recover() {
        if(requested==null) return;
        if(failed) { open(requested); return; }
        failed=true;
        browser.stopLoading();
        status.setText("已停止等待");
        retry.setText(searching()?"重试搜索":"重试首页");
    }

    void reset() {
        status.removeCallbacks(slow);
        requested=null;
        pageUrl=null;
        failed=false;
        retry.setVisibility(View.GONE);
    }

    void started(String url) {
        // WebView can report HTTP errors before it starts displaying the error document.
        if(url.equals(requested)) return;
        // A redirect or user navigation leaves the scope of the original action.
        reset();
        pageUrl=url;
        status.setText("正在打开  "+origin);
    }

    void finished(String url) {
        if(failed || !url.equals(pageUrl)) return;
        reset();
        status.setText(origin);
    }

    void error(WebResourceRequest req,int code) {
        if(failed || !req.isForMainFrame() || !req.getUrl().toString().equals(pageUrl)) return;
        failed=true;
        status.removeCallbacks(slow);
        boolean retryable=requested!=null && "GET".equals(req.getMethod()) &&
                (code==0 || code==408 || code>=500);
        if(retryable) {
            retry.setText(searching()?"重试搜索":"重试首页");
            retry.setVisibility(View.VISIBLE);
        } else retry.setVisibility(View.GONE);
        if(code==0) status.setText("无法打开，请检查站点地址和网络");
        else if(code==429) status.setText("请求过于频繁，请稍后再试");
        else status.setText("站点返回 "+code+(retryable?"":"，可从站点首页搜索"));
    }
}
