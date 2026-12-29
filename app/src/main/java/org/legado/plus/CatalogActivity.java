// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.text.InputType;
import android.view.*;
import android.view.inputmethod.*;
import android.webkit.*;
import android.widget.*;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import androidx.webkit.WebMessageCompat;
import java.io.*;
import java.net.URL;
import java.util.Collections;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;

/** Site-owned search results and volume selection, with local import on confirmation. */
public final class CatalogActivity extends Page implements ProgressPanel.Reader {
    private static final java.util.concurrent.Executor IO=java.util.concurrent.Executors.newSingleThreadExecutor();
    private ReaderOpening opening;
    private int readVersion;
    private boolean active;
    private boolean comics,fromBrowser;
    private String owner,key,origin,profile;
    private SharedPreferences prefs;
    private LinearLayout body;
    private WebView web;
    private TextView status;
    private CatalogTransfers transfers;
    private CatalogSearch bookSearch;
    private CatalogLibrary downloads;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        owner=DavAccount.get(this).id;
        prefs=getSharedPreferences("reading-sites",MODE_PRIVATE);
        if(getIntent().getBooleanExtra("downloads",false)) {
            body=root();
            downloads=new CatalogLibrary(this,body,prefs,owner,IO);
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        comics=getIntent().getBooleanExtra("comics",false);
        key=CatalogHistory.key(comics,owner);
        origin=prefs.getString(key,"");
        profile=prefs.getString(key+".profile",null);
        if(origin.isEmpty() || profile==null) setup();
        else browse();
    }

    private LinearLayout header(boolean settings) {
        body=root();
        LinearLayout bar=row();
        bar.setPadding(dp(6),dp(6),dp(12),dp(6));
        tool(bar,"back","返回",this::onBackPressed);
        add(bar,line(comics?"Kmoe 漫画":"Z-Library",19,INK,true),0,AUTO,1);
        if(!settings) {
            tool(bar,"read","站点首页",()->web.loadUrl(origin+"/"));
            tool(bar,"tune","站点设置",()->transfers.leave(()->{ fromBrowser=true; setup(); }));
        }
        body.addView(bar);
        rule(body);
        return body;
    }

    private EditText field(String hint,int type) {
        EditText t=new EditText(this);
        t.setHint(hint);
        t.setSingleLine();
        t.setSaveEnabled(false);
        t.setInputType(type);
        t.setTextSize(16);
        t.setTextColor(INK);
        t.setHintTextColor(SUB);
        t.setBackground(fill(SOFT,14));
        t.setPadding(dp(14),dp(10),dp(14),dp(10));
        t.setMinHeight(dp(48));
        return t;
    }

    private void setup() {
        release();
        header(true);
        ScrollView scroll=new ScrollView(this);
        body.addView(scroll);
        LinearLayout form=column();
        scroll.addView(form);
        form.setPadding(dp(20),dp(24),dp(20),dp(20));
        form.addView(label("站点地址",18,INK,true));
        gap(form,8);
        form.addView(label("填写你使用的站点首页地址。需要登录时，请在站内完成。地址和登录状态仅保存在这台手机上。",14,SUB,false));
        gap(form,8);
        form.addView(label("遇到一次性下载链接，可长按链接直接选择文件，避免提前消耗下载次数。",14,SUB,false));
        gap(form,18);
        EditText host=field("https://",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
        host.setText(origin);
        form.addView(host);
        gap(form,14);
        form.addView(button("进入站点",true,()->{
            String entered=host.getText().toString().trim();
            if(!entered.contains("://")) entered="https://"+entered;
            try {
                URL url=CatalogDownload.checked(this,entered);
                if(!url.getPath().matches("/?") || url.getQuery()!=null || url.getRef()!=null) throw new IOException();
                String site=url.getProtocol()+"://"+url.getAuthority();
                if(!site.equals(origin) || profile==null) {
                    SourceSessions.discard(profile);
                    profile="catalog"+UUID.randomUUID().toString().replace("-","");
                    origin=site;
                    synchronized(prefs) {
                        prefs.edit().putString(key,origin).putString(key+".profile",profile)
                                .remove(key+".imports").apply();
                    }
                }
                hideKeyboard(host);
                browse();
            } catch(IOException bad) { host.setError("请填写 HTTPS 站点首页，去掉路径和参数"); }
        }));
        if(profile!=null) {
            gap(form,12);
            form.addView(button("清除地址和登录状态",false,()->{
                synchronized(prefs) {
                    prefs.edit().remove(key).remove(key+".profile").remove(key+".imports").apply();
                }
                SourceSessions.discard(profile);
                origin="";
                profile=null;
                fromBrowser=false;
                setup();
            }));
        }
    }

    private void hideKeyboard(View v) {
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(v.getWindowToken(),0);
    }

    private void browse() {
        fromBrowser=false;
        try {
            if(!SourceSessions.supported()) throw new IllegalStateException();
            header(false);
            LinearLayout search=row();
            search.setPadding(dp(14),dp(6),dp(14),dp(6));
            EditText text=field(comics?"输入漫画名":"输入书名或作者",InputType.TYPE_CLASS_TEXT);
            text.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
            Runnable submit=()->{
                String q=text.getText().toString().trim();
                if(q.isEmpty() || q.equals(".") || q.equals("..")) { text.setError("请输入关键词"); return; }
                hideKeyboard(text);
                web.requestFocus();
                web.loadUrl(comics?origin+"/list.php?s="+Uri.encode(q):bookSearch.address(q));
            };
            text.setOnEditorActionListener((v,action,event)->{
                if(action!=EditorInfo.IME_ACTION_SEARCH) return false;
                submit.run();
                return true;
            });
            add(search,text,0,AUTO,1);
            gap(search,10);
            search.addView(button("搜索",true,submit));
            gap(search,8);
            if(comics) {
                search.addView(button("选卷",false,()->transfers.pickVolumes(web)));
            } else {
                bookSearch=new CatalogSearch(this,origin,text,submit);
                search.addView(bookSearch.button);
            }
            body.addView(search);
            status=line(origin,13,SUB,false);
            status.setPadding(dp(16),0,dp(16),dp(8));
            body.addView(status);
            rule(body);
            web=new WebView(this);
            WebViewCompat.setProfile(web,profile);
            web.setSaveEnabled(false);
            WebSettings s=web.getSettings();
            s.setAllowContentAccess(false);
            s.setAllowFileAccess(false);
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
            s.setJavaScriptEnabled(true);
            s.setDomStorageEnabled(true);
            WebViewCompat.getProfile(web).getCookieManager().setAcceptThirdPartyCookies(web,false);
            add(body,web,FULL,0,1);
            transfers=new CatalogTransfers(this,prefs,owner,key,origin,profile,status,body);
            CatalogTransfers current=transfers;
            web.setWebViewClient(new Site(origin));
            web.setDownloadListener((link,agent,disposition,mime,length)->current.offer(link,disposition,mime));
            bindDownloads(web,current);
            web.loadUrl(origin+"/");
        } catch(RuntimeException unavailable) {
            setup();
            message("请先更新 Android 系统 WebView 再打开站点");
        }
    }

    private void bindDownloads(WebView browser,CatalogTransfers current) {
        // Opaque URLs have no filename until the response. Long press opts into file handling.
        browser.setOnLongClickListener(v->{
            WebView.HitTestResult hit=browser.getHitTestResult();
            if(hit==null || (hit.getType()!=WebView.HitTestResult.SRC_ANCHOR_TYPE &&
                    hit.getType()!=WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) || hit.getExtra()==null) return false;
            try {
                proposeLink(browser,current,CatalogDownload.checked(this,hit.getExtra()));
                return true;
            } catch(IOException bad) { return false; }
        });
        // A download attribute can bypass shouldOverrideUrlLoading. The page can only
        // propose a link for manual confirmation, never start a transfer or read app data.
        if(!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) ||
                !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return;
        current.blobs.bind(browser);
        var allowed=Collections.singleton(origin);
        WebViewCompat.addWebMessageListener(browser,"legadoBookLink",allowed,
                (view,message,source,main,reply)->{
            if(!main || view!=web || message.getType()!=WebMessageCompat.TYPE_STRING) return;
            String data=message.getData();
            if(data==null || data.length()>16384) return;
            try {
                if(!OnlineRequest.sameOrigin(origin,source.toString())) return;
                JSONArray fields=new JSONArray(data);
                URL url=CatalogDownload.checked(this,fields.getString(0));
                if(!OnlineRequest.sameOrigin(origin,url.toString())) return;
                current.propose(url,fields.getString(1),fields.getString(2));
            } catch(IOException|JSONException invalid) { /* Ignore unsupported links. */ }
        });
        WebViewCompat.addDocumentStartJavaScript(browser,"""
            if (window === window.top) {
                window.addEventListener('click', event => {
                    if (!event.isTrusted || event.defaultPrevented || event.button !== 0) return;
                    const link = event.target.closest?.('a[href][download]');
                    if (!link || link.protocol==='blob:' || link.origin !== location.origin || !window.legadoBookLink) return;
                    const data = JSON.stringify([link.href, link.download.slice(0, 250),
                        (link.innerText || '').trim().slice(0, 64)]);
                    if (data.length > 16384) return;
                    window.legadoBookLink.postMessage(data);
                    event.preventDefault();
                });
            }
            """,allowed);
    }

    // Ask WebView for the tapped anchor's title without fetching its target. Never
    // use a stale hit-test result for a different link after navigation.
    private void proposeLink(WebView browser,CatalogTransfers current,URL url) {
        if(CatalogAttachment.isFile(url)) {
            current.propose(url,"","");
            return;
        }
        Handler handler=new Handler(getMainLooper(),message->{
            Bundle data=message.getData();
            if(browser==web && current==transfers) {
                String label=url.toString().equals(data.getString("url"))?data.getString("title"):"";
                current.propose(url,"",label);
            }
            return true;
        });
        browser.requestFocusNodeHref(handler.obtainMessage());
    }

    private final class Site extends WebViewClient {
        final String site;
        Site(String site) { this.site=site; }
        @Override public boolean shouldOverrideUrlLoading(WebView view,WebResourceRequest req) {
            if(view!=web) return true;
            if(!req.isForMainFrame()) return false;
            String link=req.getUrl().toString();
            if(link.startsWith("blob:")) {
                transfers.blobs.offer(link,"");
                return true;
            }
            try {
                URL u=CatalogDownload.checked(CatalogActivity.this,link);
                if(bookSearch!=null && "GET".equals(req.getMethod()) && OnlineRequest.sameOrigin(site,link)
                        && CatalogSearch.query(req.getUrl())!=null) {
                    String filtered=bookSearch.pageLink(req.getUrl());
                    if(filtered==null) return false;
                    view.loadUrl(filtered);
                    return true;
                }
                if("GET".equals(req.getMethod()) && (CatalogAttachment.isFile(u) || CatalogAttachment.isDownload(u))) {
                    proposeLink(view,transfers,u);
                    return true;
                }
                if(OnlineRequest.sameOrigin(site,link)) return false;
            } catch(IOException ignored) {}
            status.setText("仅支持本站浏览和图书直链");
            return true;
        }
        @Override public WebResourceResponse shouldInterceptRequest(WebView view,WebResourceRequest req) {
            try {
                String link=req.getUrl().toString();
                URL url=CatalogDownload.checked(CatalogActivity.this,link);
                if(!req.isForMainFrame() || OnlineRequest.sameOrigin(site,link)) {
                    OnlineRequest.destination(getApplicationContext(),url);
                    return null;
                }
            } catch(IOException ignored) {}
            return new WebResourceResponse("text/plain","UTF-8",new ByteArrayInputStream(new byte[0]));
        }
        @Override public void onPageStarted(WebView view,String url,android.graphics.Bitmap icon) {
            if(view==web) {
                transfers.newDocument();
                status.setText("正在打开  "+site);
            }
        }
        @Override public void doUpdateVisitedHistory(WebView view,String url,boolean reload) {
            if(view==web && bookSearch!=null) bookSearch.visited(url);
        }
        @Override public void onPageFinished(WebView view,String url) {
            if(view==web && bookSearch!=null) bookSearch.detect(view,url);
            if(view==web && status.getText().toString().startsWith("正在打开")) status.setText(site);
        }
        @Override public void onReceivedError(WebView v,WebResourceRequest req,WebResourceError err) {
            if(v==web && req.isForMainFrame()) status.setText("无法打开，请检查站点地址和网络");
        }
        @Override public void onReceivedHttpError(WebView v,WebResourceRequest req,WebResourceResponse resp) {
            if(v==web && req.isForMainFrame()) status.setText("站点返回 "+resp.getStatusCode()+"，可从站点首页搜索");
        }
    }

    private boolean valid(int version) {
        return active && version==readVersion && !isFinishing() && !isDestroyed()
                && owner.equals(DavAccount.get(this).id) && (downloads!=null ||
                transfers!=null && profile.equals(prefs.getString(key+".profile",null)));
    }

    @Override public void readSelected(String account,String id,boolean useLocal) {
        if(!owner.equals(account) || opening!=null || !valid(readVersion)) return;
        int version=++readVersion;
        long start=android.os.SystemClock.uptimeMillis();
        String keyId=CloudShelf.id(id);
        IO.execute(()->{
            Books books=new Books(this);
            Books.Book book=CatalogHistory.available(this,books,owner,id);
            boolean conflict;
            try {
                conflict=!useLocal && !owner.isEmpty() && DavAccount.get(this).library &&
                        ProgressChoice.conflicts(CloudShelf.journal(this,owner)).has(keyId);
            } catch(JSONException invalid) {
                runOnUiThread(()->{ if(valid(version)) message("无法读取进度，请在书架检查同步状态"); });
                return;
            }
            runOnUiThread(()->{
                if(!valid(version)) return;
                if(book==null) {
                    message("本机原件不可用，请重新选择下载");
                    if(downloads!=null) downloads.refresh();
                    return;
                }
                if(conflict) { ProgressPanel.show(this,owner,keyId,id); return; }
                if(useLocal) {
                    startActivity(new android.content.Intent(this,BookActivity.class).putExtra("book",id)
                            .putExtra("fromCatalog",true));
                    return;
                }
                ReaderOpening request=ReaderOpening.show(this,body,book,start);
                opening=request;
                Sync.open(this,book,(ready,result,notes)->{
                    if(!valid(version)) return;
                    readVersion++;
                    if(ready==null) { closeOpening(); message(result); return; }
                    request.launch(this,ready.id,-1);
                });
                if(version==readVersion) request.preload(IO,books,book,-1,
                        getSharedPreferences("home",MODE_PRIVATE).getInt("offset:"+id,0));
            });
        });
    }

    private void closeOpening() {
        readVersion++;
        if(opening!=null) { opening.close(); opening=null; }
    }
    @Override protected void onResume() {
        super.onResume();
        active=true;
        if(downloads!=null) downloads.refresh();
    }
    @Override protected void onPause() {
        active=false;
        if(downloads!=null) downloads.pause();
        closeOpening();
        super.onPause();
    }
    @Override public void onBackPressed() {
        if(opening!=null) { closeOpening(); return; }
        readVersion++;
        if(web!=null && web.canGoBack()) web.goBack();
        else if(transfers!=null) transfers.leave(this::finish);
        else if(fromBrowser) browse();
        else finish();
    }
    private void release() {
        closeOpening();
        if(bookSearch!=null) { bookSearch.close(); bookSearch=null; }
        if(transfers!=null) { transfers.close(); transfers=null; }
        if(web==null) return;
        if(web.getParent() instanceof ViewGroup parent) parent.removeView(web);
        web.stopLoading();
        web.destroy();
        web=null;
    }
    @Override protected void onDestroy() {
        release();
        super.onDestroy();
    }
}
