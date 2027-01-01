// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputFilter;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.*;
import android.widget.*;
import androidx.webkit.WebViewCompat;
import java.io.IOException;

/** The official site renders and authenticates its own pages in an isolated profile.
 * No page script, cookie or password is passed to imported rules or to WebDAV. */
public final class WebSourceActivity extends Page {
    private LinearLayout screen;
    private WebView web;
    private ProgressBar progress;
    private EditText query;
    private String owner;
    private SourceRule rule;
    private WebSource site;
    private String requested;

    static void open(Page host,String owner,Sources.Item item,String term,boolean login) {
        if(!SourceSessions.current(host,owner,item.url,item.version)) {
            host.message("书源已停用、移除或更新，请重新选择");
            return;
        }
        host.startActivity(new Intent(host,WebSourceActivity.class)
                .putExtra("owner",owner).putExtra("url",item.url).putExtra("version",item.version)
                .putExtra("term",term).putExtra("login",login));
    }

    private boolean current() {
        return rule!=null && SourceSessions.current(this,owner,rule.item.url,rule.version);
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        owner=getIntent().getStringExtra("owner");
        try {
            rule=Sources.load(this).rules.get(getIntent().getStringExtra("url"));
        } catch(IOException unavailable) { finish(); return; }
        if(!current() || rule.item.web==null || !rule.version.equals(getIntent().getStringExtra("version"))) {
            finish(); return;
        }
        site=rule.item.web;
        screen=root();
        LinearLayout bar=row();
        bar.setPadding(dp(6),dp(6),dp(10),dp(6));
        tool(bar,"back","返回",this::onBackPressed);
        add(bar,line(rule.item.name,19,INK,true),0,AUTO,1);
        if(!site.shelf.isEmpty()) {
            bar.addView(button("网站书架",false,()->visit(site.shelf)));
            gap(bar,6);
        }
        bar.addView(button("登录",true,()->visit(site.login)));
        screen.addView(bar);
        rule(screen);
        landing();
        if(getIntent().getBooleanExtra("login",false)) visit(site.login);
        else {
            String term=getIntent().getStringExtra("term");
            if(term!=null && !term.trim().isEmpty()) {query.setText(term); search();}
        }
    }

    private void landing() {
        release();
        while(screen.getChildCount()>2) screen.removeViewAt(2);
        ScrollView scroll=new ScrollView(this);
        LinearLayout body=column();
        body.setPadding(dp(20),dp(24),dp(20),dp(24));
        scroll.addView(body,FULL,AUTO);
        add(screen,scroll,FULL,0,1);
        LinearLayout search=row();
        query=new EditText(this);
        query.setSingleLine();
        query.setHint("书名或作者");
        query.setContentDescription("书名或作者");
        query.setTextSize(16);
        query.setTextColor(INK);
        query.setHintTextColor(SUB);
        query.setFilters(new InputFilter[]{new InputFilter.LengthFilter(120)});
        query.setBackground(fill(SOFT,14));
        query.setPadding(dp(12),0,dp(8),0);
        query.setImeOptions(EditorInfo.IME_ACTION_SEARCH|EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        query.setOnEditorActionListener((v,action,event)->{
            if(event==null || event.getAction()==android.view.KeyEvent.ACTION_DOWN) search();
            return true;
        });
        add(search,query,0,dp(48),1);
        gap(search,10);
        search.addView(button("搜索",true,this::search));
        body.addView(search);
        if(!site.library.isEmpty()) {
            gap(body,18);
            body.addView(button("浏览网站书库",false,()->visit(site.library)));
        }
        gap(body,24);
        body.addView(label(site.host,17,INK,true));
        gap(body,8);
        body.addView(label("在网站内搜书和阅读，可读章节由网站提供。登录仅用于本机，请核对域名后再输入账号。",15,SUB,false));
    }

    private void search() {
        String address=site.search(query.getText().toString());
        if(address==null) { message("请输入书名或作者"); return; }
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(query.getWindowToken(),0);
        visit(address);
    }

    private void visit(String address) {
        if(!current()) { finish(); return; }
        if(!site.allows(address)) return;
        requested=address;
        try {
            if(!SourceSessions.supported()) { fallback(address);return; }
            if(web==null) createBrowser();
            web.loadUrl(address);
        } catch(IOException | RuntimeException unavailable) { landing(); fallback(address); }
    }

    private void fallback(String address) {
        new AlertDialog.Builder(this).setTitle("用系统浏览器继续？")
                .setMessage("当前 WebView 不支持独立登录。可改用浏览器访问此书源网站，登录状态由浏览器管理。")
                .setNegativeButton("取消",null).setPositiveButton("打开",(d,w)->external(address)).show();
    }

    private void external(String address) {
        if(!current() || !site.allows(address)) return;
        try { startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(address)).addCategory(Intent.CATEGORY_BROWSABLE)); }
        catch(android.content.ActivityNotFoundException e) { message("请安装浏览器或更新系统 WebView"); }
    }

    private void createBrowser() throws IOException {
        String profile=SourceSessions.currentGrant(this,owner,rule);
        if(profile==null) {
            profile=SourceSessions.newProfile(this);
            SourceSessions.save(this,owner,rule,profile,null);
        }
        web=new WebView(this);
        WebViewCompat.setProfile(web,profile);
        WebViewCompat.getProfile(web).getCookieManager().setAcceptThirdPartyCookies(web,false);
        WebSettings options=web.getSettings();
        options.setAllowFileAccess(false);
        options.setAllowContentAccess(false);
        options.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        options.setJavaScriptEnabled(true);
        options.setDomStorageEnabled(true);
        if(site.desktopWidth>0) {
            // Use the public desktop reader, with pinch zoom for its wide layout.
            String desktop=options.getUserAgentString()
                    .replaceFirst("\\([^)]*Android[^)]*\\)","(X11; Linux x86_64)")
                    .replace(" Mobile Safari/"," Safari/").replace(" Version/4.0","");
            options.setUserAgentString(desktop);
            int width=getResources().getDisplayMetrics().widthPixels;
            web.setInitialScale(Math.max(1,Math.round(width*100f/site.desktopWidth)));
        }
        options.setUseWideViewPort(true);
        options.setLoadWithOverviewMode(true);
        options.setBuiltInZoomControls(true);
        options.setDisplayZoomControls(false);
        options.setSupportMultipleWindows(false);
        web.setSaveEnabled(false);
        web.setWebViewClient(new WebViewClient(){
            @Override public boolean shouldOverrideUrlLoading(WebView v,WebResourceRequest r) {
                if(!r.isForMainFrame()) return false;
                if(!current()) { finish(); return true; }
                if(site.allows(r.getUrl().toString())) return false;
                message("请在当前书源网站内继续操作");
                return true;
            }
            @Override public void onPageStarted(WebView v,String url,android.graphics.Bitmap icon) {
                if(v!=web) return;
                if(!site.allows(url)) { v.stopLoading();return; }
                progress.setVisibility(View.VISIBLE);
            }
            @Override public void onPageFinished(WebView v,String url) {
                if(v==web) progress.setVisibility(View.GONE);
            }
            @Override public void onReceivedError(WebView v,WebResourceRequest r,WebResourceError e) {
                if(v==web && r.isForMainFrame()) message("无法访问此书源网站，请检查网络后刷新");
            }
        });
        screen.removeViewAt(2);
        LinearLayout controls=row();
        controls.setPadding(dp(12),0,dp(10),0);
        add(controls,line(site.host,13,SUB,false),0,AUTO,1);
        tool(controls,"search","重新搜书",this::landing);
        tool(controls,"refresh","刷新网页",()->web.reload());
        controls.addView(button("浏览器",false,()->external(requested)));
        screen.addView(controls);
        progress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        screen.addView(progress,FULL,dp(3));
        add(screen,web,FULL,0,1);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    private void release() {
        if(web==null) return;
        WebView old=web;
        web=null;
        screen.removeView(old);
        old.stopLoading();
        old.destroy();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    @Override protected void onResume() {
        super.onResume();
        if(!current()) finish();
    }
    @Override public void onBackPressed() {
        if(web==null) finish();
        else if(web.canGoBack()) web.goBack();
        else landing();
    }
    @Override protected void onDestroy() { release(); super.onDestroy(); }
}
