// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.net.Uri;
import android.webkit.WebView;
import android.widget.EditText;
import android.widget.TextView;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Browser-only format controls for the book site. Search terms live only in this visit. */
final class CatalogSearch {
    private enum Format {
        ALL("格式"), EPUB("EPUB","epub"), KINDLE("Kindle","azw3","mobi"),
        PDF("PDF","pdf"), AZW3("AZW3","azw3"), MOBI("MOBI","mobi");
        final String title;
        final String[] extensions;
        Format(String title,String... extensions) { this.title=title; this.extensions=extensions; }
    }

    private static final String[] OPTIONS={"全部格式","EPUB","Kindle（AZW3、MOBI）","PDF","AZW3","MOBI"};
    private static final List<String> FIELDS=Arrays.asList("e[]","extensions[]","formats[]");
    private final CatalogActivity page;
    private final String origin;
    private final EditText text;
    private final Runnable submit;
    final TextView button;
    private Format format=Format.ALL;
    private String field="e[]";
    private boolean detected;
    private AlertDialog dialog;
    private boolean closed;
    private String resultQuery;

    CatalogSearch(CatalogActivity page,String origin,EditText text,Runnable submit) {
        this.page=page;
        this.origin=origin;
        this.text=text;
        this.submit=submit;
        button=page.button(format.title,false,this::choose);
        setFormat(Format.ALL);
    }

    private void choose() {
        if(dialog!=null) return;
        dialog=new AlertDialog.Builder(page,Page.dialogTheme)
                .setTitle("图书格式")
                .setSingleChoiceItems(OPTIONS,format.ordinal(),(d,index)->{
                    d.dismiss();
                    Format next=Format.values()[index];
                    if(format==next) return;
                    setFormat(next);
                    String q=text.getText().toString().trim();
                    if(!q.isEmpty() && q.equals(resultQuery)) submit.run();
                })
                .setNegativeButton("取消",null).create();
        dialog.setOnDismissListener(d->dialog=null);
        dialog.show();
        int width=page.getResources().getDisplayMetrics().widthPixels;
        dialog.getWindow().setLayout(Math.min(width,page.dp(460)),Page.AUTO);
    }

    void close() {
        closed=true;
        if(dialog!=null) dialog.dismiss();
    }

    private void setFormat(Format next) {
        format=next;
        button.setText(format.title);
        button.setContentDescription("图书格式，"+OPTIONS[format.ordinal()]);
    }

    private String filtered(Uri uri) {
        Uri.Builder builder=uri.buildUpon();
        for(String value:format.extensions) builder.appendQueryParameter(field,value);
        return builder.build().toString();
    }

    String address(String query) {
        if(format!=Format.ALL && !detected) page.message("未识别站点的格式选项，请核对搜索结果");
        return filtered(Uri.parse(origin+"/s/"+Uri.encode(query)));
    }

    private boolean sameSite(String url) {
        try { return url!=null && OnlineRequest.sameOrigin(origin,url); }
        catch(IOException bad) { return false; }
    }

    // Read only the name of a format control. Do not inspect the other form fields.
    void detect(WebView browser,String url) {
        if(detected || !sameSite(url)) return;
        browser.evaluateJavascript("""
            (() => {
              for(const name of ['e[]','extensions[]','formats[]']) {
                if(document.querySelector('select[name="'+name+'"],input[type=checkbox][name="'+name+'"]'))
                  return name;
              }
              return null;
            })()
            """,value->{
                if(closed || detected || !url.equals(browser.getUrl())) return;
                for(String name:FIELDS) if(("\""+name+"\"").equals(value)) {
                    field=name;
                    detected=true;
                    break;
                }
            });
    }

    static String query(Uri uri) {
        List<String> path=uri.getPathSegments();
        return path.size()==2 && path.get(0).equals("s") ? path.get(1):null;
    }

    // Already checked for same origin by the WebView client. Only extend bare paging links.
    String pageLink(Uri target) {
        if(format==Format.ALL || resultQuery==null || !resultQuery.equals(query(target))) return null;
        String params=target.getEncodedQuery();
        return params!=null && params.matches("(?:page|p)=[1-9][0-9]{0,7}") ? filtered(target):null;
    }

    void visited(String url) {
        resultQuery=null;
        if(!sameSite(url)) return;
        Uri uri=Uri.parse(url);
        String q=query(uri);
        if(q==null) return;
        resultQuery=q;
        if(!text.getText().toString().equals(q)) {
            text.setText(q);
            text.setSelection(q.length());
        }
        Set<String> extensions=new HashSet<>();
        String params=uri.getEncodedQuery();
        if(params!=null) for(String part:params.split("&")) {
            int eq=part.indexOf('=');
            if(eq<=0) continue;
            String name=Uri.decode(part.substring(0,eq));
            if(FIELDS.contains(name)) {
                field=name;
                extensions.add(Uri.decode(part.substring(eq+1)).toLowerCase(Locale.ROOT));
            }
        }
        for(Format candidate:Format.values()) {
            if(extensions.size()==candidate.extensions.length && extensions.containsAll(Arrays.asList(candidate.extensions))) {
                setFormat(candidate);
                return;
            }
        }
        setFormat(Format.ALL);
    }
}
