// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.*;
import android.app.AlertDialog;
import org.json.*;
import org.legado.plus.ResourceSync.Kind;

public final class CloudActivity extends Page {
    private EditText url,user,password;
    private Switch allowHttp,automatic,library,annotations,stats,groups,sources,fonts,dictionaries;
    private String approvedAddress="",savedAddress="";
    private boolean bindingHttp;
    private TextView status,save,disconnect,test;
    private View cloudFonts,cloudDictionaries;
    private LinearLayout choices;
    private ScrollView scroll;
    private boolean working;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        DavAccount a=DavAccount.get(this);
        LinearLayout root=root(),top=row();
        top.setPadding(dp(8),dp(5),dp(16),dp(5));
        tool(top,"back","返回",this::finish);
        add(top,line("云端同步",22,INK,true),0,AUTO,1);
        top.addView(line("WebDAV",14,GREEN,true));
        root.addView(top,FULL,AUTO);
        rule(root);
        scroll=new ScrollView(this);
        add(root,scroll,FULL,0,1);
        LinearLayout body=column();
        body.setPadding(dp(20),dp(18),dp(20),dp(24));
        scroll.addView(body);
        status=label(DavAccount.prefs(this).getString("status",a.id.isEmpty() ?
            "填写 Kindle 上的 WebDAV 地址和账号，即可共用书架。":"等待同步"),15,GREEN,true);
        status.setBackground(fill(SOFT,16));
        status.setPadding(dp(16),dp(14),dp(16),dp(14));
        body.addView(status,FULL,AUTO);
        choices=column();
        body.addView(choices);
        conflicts();
        gap(body,15);
        LinearLayout form=column();
        form.setPadding(dp(16),dp(4),dp(16),dp(4));
        form.setBackground(fill(WHITE,16));
        body.addView(form,FULL,AUTO);
        url=field(form,"服务器地址","https://…/dav/",a.url,InputType.TYPE_TEXT_VARIATION_URI);
        rule(form);
        user=field(form,"账号","WebDAV 用户名",a.user,InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        rule(form);
        password=field(form,"密码",a.id.isEmpty()?"请输入应用密码":"已保存，留空沿用","",InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setSaveEnabled(false);
        password.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        rule(form);
        allowHttp=toggle(form,"允许 HTTP",a.allowHttp);
        allowHttp.setSaveEnabled(false);
        savedAddress=a.url;
        approvedAddress=a.allowHttp?a.url:"";
        allowHttp.setOnCheckedChangeListener((view,checked)->httpChanged(checked));
        url.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence value,int start,int count,int after) {}
            public void onTextChanged(CharSequence value,int start,int before,int count) {}
            public void afterTextChanged(android.text.Editable value) {
                String address=value.toString().trim();
                boolean saved=!savedAddress.isEmpty() && savedAddress.equals(address);
                if(!address.equals(approvedAddress))
                    bindHttp(saved && DavAccount.get(CloudActivity.this).allowHttp?address:"");
                password.setHint(saved?"已保存，留空沿用":"请输入应用密码");
                if(working) return;
                status.setTextColor(GREEN);
                status.setText(address.regionMatches(true,0,"http://",0,7) && !allowHttp.isChecked() ?
                        DavEndpoint.DISABLED:"请测试当前地址的连接");
            }
        });
        if(a.httpBlocked()) {
            status.setText(DavEndpoint.DISABLED);
            status.setTextColor(Page.ERROR);
        }
        gap(body,16);
        LinearLayout options=column();
        options.setPadding(dp(16),dp(3),dp(16),dp(3));
        options.setBackground(fill(WHITE,16));
        body.addView(options,FULL,AUTO);
        automatic=toggle(options,"自动同步",a.auto);
        rule(options);
        library=toggle(options,"书架、原书与进度",a.library);
        rule(options);
        groups=toggle(options,"书架分组和置顶",a.groups);
        rule(options);
        annotations=toggle(options,"书签、划线与笔记",a.annotations);
        rule(options);
        stats=toggle(options,"阅读统计",a.stats);
        rule(options);
        sources=toggle(options,"书源规则",a.sources);
        rule(options);
        fonts=toggle(options,"自备字体",a.fonts);
        rule(options);
        dictionaries=toggle(options,"离线词典",a.dictionaries);
        rule(options);
        cloudFonts=resourceLink(options,Kind.FONT);
        rule(options);
        cloudDictionaries=resourceLink(options,Kind.DICTIONARY);
        gap(body,12);
        body.addView(label("开启字体或词典同步后，会上传本机导入的该类文件。其他设备按需下载，生词本仅保存在本机。",14,SUB,false));
        gap(body,12);
        TextView help=label("书架同步包含自定义封面，仅传保留原色的缩略图。开启自动同步和书架同步后，支持的本地原书也会上传。云端书打开时暂存，点阅读页顶部的下载图标可离线保留。分组和置顶可单独同步。开启阅读统计后，将同步本机历次阅读的书名、日期和时长。书源规则默认关闭，开启后会同步完整规则、启停和删除操作。请检查规则中是否含有私密信息。",13,SUB,false);
        help.setLineSpacing(dp(3),1);
        body.addView(help);
        gap(body,18);
        LinearLayout actions=row();
        test=button("测试连接",false,()->submit(true));
        save=button(syncLabel(a),true,()->submit(false));
        android.widget.CompoundButton.OnCheckedChangeListener changed=(view,value)->save.setText(hasSelection()?"保存并同步":"保存设置");
        library.setOnCheckedChangeListener(changed);
        annotations.setOnCheckedChangeListener(changed);
        automatic.setOnCheckedChangeListener(changed);
        stats.setOnCheckedChangeListener(changed);
        groups.setOnCheckedChangeListener(changed);
        sources.setOnCheckedChangeListener(changed);
        fonts.setOnCheckedChangeListener(changed);
        dictionaries.setOnCheckedChangeListener(changed);
        android.text.TextWatcher reset=new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence v,int start,int count,int after) {}
            public void onTextChanged(CharSequence v,int start,int before,int count) {}
            public void afterTextChanged(android.text.Editable value) {
                if(working || DavAccount.get(CloudActivity.this).id.isEmpty()) return;
                fonts.setChecked(false);
                dictionaries.setChecked(false);
            }
        };
        url.addTextChangedListener(reset);
        user.addTextChangedListener(reset);
        add(actions,test,0,AUTO,1);
        gap(actions,10);
        add(actions,save,0,AUTO,1);
        actions.setPadding(dp(20),dp(10),dp(20),dp(10));
        if(android.os.Build.VERSION.SDK_INT>=30) {
            // Page already reserves system bars. Keep both actions above the IME.
            actions.setOnApplyWindowInsetsListener((v,insets)->{
                int keyboard=insets.getInsets(android.view.WindowInsets.Type.ime()).bottom;
                int bars=insets.getInsets(android.view.WindowInsets.Type.systemBars() |
                        android.view.WindowInsets.Type.displayCutout()).bottom;
                v.setPadding(dp(20),dp(10),dp(20),dp(10)+Math.max(0,keyboard-bars));
                return insets;
            });
        }
        root.addView(actions,FULL,AUTO);
        gap(body,12);
        disconnect=button("断开连接",false,()->{
            if(working) return;
            new AlertDialog.Builder(this).setTitle("断开 WebDAV？")
                .setMessage("移除本机保存的账号和密码。已下载的书、阅读记录和云端文件都会保留。")
                .setNegativeButton("取消",null).setPositiveButton("断开",(d,i)->{
                    busy(true);
                    Sync.disconnect(this,this::finish);
                }).show();
        });
        body.addView(disconnect,FULL,AUTO);
        disconnect.setVisibility(a.id.isEmpty()?View.GONE:View.VISIBLE);
    }
    private EditText field(LinearLayout parent,String title,String hint,String initial,int type) {
        gap(parent,10);
        parent.addView(line(title,13,GREEN,true));
        EditText e=new EditText(this);
        e.setSingleLine(true);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | type);
        e.setTextSize(16);
        e.setBackground(null);
        e.setTextColor(INK);
        e.setHintTextColor(SUB);
        e.setHint(hint);
        e.setText(initial);
        e.setContentDescription(title);
        e.setPadding(0,0,0,dp(2));
        parent.addView(e,FULL,dp(46));
        return e;
    }
    private Switch toggle(LinearLayout parent,String caption,boolean value) {
        Switch s=new Switch(this);
        s.setText(caption);
        s.setTextColor(INK);
        s.setTextSize(16);
        s.setChecked(value);
        parent.addView(s,FULL,dp(53));
        return s;
    }
    private void bindHttp(String address) {
        approvedAddress=address;
        bindingHttp=true;
        allowHttp.setChecked(!address.isEmpty());
        bindingHttp=false;
    }
    private void httpChanged(boolean checked) {
        if(bindingHttp) return;
        String address=url.getText().toString().trim();
        bindHttp("");
        if(!checked) {
            DavAccount.disableHttp(this,DavEndpoint.normalize(address,true));
            status.setText(DavEndpoint.DISABLED);
            status.setTextColor(Page.ERROR);
            return;
        }
        try {
            if(!DavEndpoint.normalize(address,true).startsWith("http://")) {
                message("当前使用 HTTPS，无需打开「允许 HTTP」");
                return;
            }
        } catch(DavEndpoint.Invalid invalid) {
            message(invalid.getMessage());
            return;
        }
        new AlertDialog.Builder(this).setTitle("允许此地址使用 HTTP？")
            .setMessage("HTTP 会明文传输账号、密码和同步内容。请只在可信网络中使用，建议优先选用 HTTPS。")
            .setNegativeButton("取消",null).setPositiveButton("允许",(d,i)->{
                if(!address.equals(url.getText().toString().trim())) return;
                bindHttp(address);
                status.setText("已允许本次连接使用 HTTP，同步时保存设置");
                status.setTextColor(GREEN);
            }).show();
    }
    private View resourceLink(LinearLayout parent,Kind kind) {
        LinearLayout link=row();
        link.setMinimumHeight(dp(53));
        link.setPadding(0,dp(8),0,dp(8));
        add(link,label("云端"+kind.title,16,INK,false),0,AUTO,1);
        link.addView(line("按需下载",14,GREEN,true));
        gap(link,6);
        link.addView(new Glyph(this,"next",GREEN,17),dp(20),dp(22));
        action(link,null,()->browseResources(kind));
        parent.addView(link,FULL,AUTO);
        return link;
    }
    private void browseResources(Kind kind) {
        Switch option=kind==Kind.FONT?fonts:dictionaries;
        if(!option.isChecked()) {
            message("请先开启「"+option.getText()+"」并保存同步设置"); return;
        }
        DavAccount saved=DavAccount.get(this);
        if(saved.id.isEmpty() || !user.getText().toString().trim().equals(saved.user)
                || !url.getText().toString().trim().equals(saved.url) || !kind.enabled(saved)
                || !password.getText().toString().isEmpty()) {
            message("请先保存并同步，再查看云端"+kind.title); return;
        }
        startActivity(new android.content.Intent(this,ReadingResourcesActivity.class)
                .putExtra(ReadingResourcesActivity.EXTRA_KIND,kind.key));
    }
    private void busy(boolean value) {
        working=value;
        for(View item:new View[]{save,test,disconnect,user,url,password,allowHttp,automatic,library,annotations,stats,groups,sources,fonts,dictionaries,cloudFonts,cloudDictionaries}) item.setEnabled(!value);
        if(value) { status.setText("正在同步…"); save.setText("同步中…"); }
    }
    private String syncLabel(DavAccount account) {
        return account.id.isEmpty()?"连接并同步":account.hasContent()?"立即同步":"保存设置";
    }
    private boolean hasSelection() {
        return library.isChecked() || annotations.isChecked() || stats.isChecked() || groups.isChecked()
                || sources.isChecked() || fonts.isChecked() || dictionaries.isChecked();
    }
    private void submit(boolean check) {
        if(working) return;
        getSystemService(android.view.inputmethod.InputMethodManager.class)
                .hideSoftInputFromWindow(url.getWindowToken(),0);
        scroll.post(()->scroll.scrollTo(0,0));
        String address=url.getText().toString().trim();
        if(!check && !hasSelection()) {
            // Revoking the last category must also work while offline.
            DavAccount saved=DavAccount.get(this);
            if(saved.id.isEmpty() || !saved.url.equals(address) || !saved.user.equals(user.getText().toString().trim())) {
                message("连接新账号前请至少选择一项同步内容"); return;
            }
        }
        boolean http=allowHttp.isChecked() && address.equals(approvedAddress);
        CharSequence caption=save.getText();
        busy(true);
        status.setTextColor(GREEN);
        if(check) {
            save.setText(caption);
            status.setText("正在测试连接…");
            Sync.probe(this,address,user.getText().toString(),password.getText().toString(),http,(b,s,ok)->{
                if(isDestroyed()) return;
                busy(false);
                status.setText(s);
                status.setTextColor(ok?GREEN:Page.ERROR);
                if(scroll.getScrollY()>status.getBottom()) message(s);
            });
            return;
        }
        Sync.configure(this,address,user.getText().toString(),password.getText().toString(),http,
            automatic.isChecked(),library.isChecked(),annotations.isChecked(),stats.isChecked(),groups.isChecked(),sources.isChecked(),
            fonts.isChecked(),dictionaries.isChecked(),this::complete);
    }
    private void complete(Books.Book ignored,String text,boolean ok) {
        if(isDestroyed() || isFinishing()) return;
        DavAccount account=DavAccount.get(this);
        savedAddress=account.url;
        if(ok) {
            password.setText("");
            url.setText(savedAddress);
        }
        busy(false);
        status.setText(text);
        status.setTextColor(ok?GREEN:Page.ERROR);
        if(!account.id.isEmpty()) {
            disconnect.setVisibility(View.VISIBLE);
            if(savedAddress.equals(url.getText().toString().trim())) password.setHint("已保存，留空沿用");
        }
        save.setText(ok || account.id.isEmpty()?syncLabel(account):"重新同步");
        if(scroll.getScrollY()>status.getBottom()) message(text);
        conflicts();
    }
    void choiceResult(String text,boolean ok) {
        status.setText(text);
        status.setTextColor(ok?GREEN:Page.ERROR);
        conflicts();
        scroll.post(()->scroll.scrollTo(0,0));
    }
    private void conflicts() {
        choices.removeAllViews();
        try {
            String account=DavAccount.get(this).id;
            android.content.SharedPreferences journal=CloudShelf.journal(this,account);
            JSONObject books=ProgressChoice.conflicts(journal);
            if(books.length()==0 || !DavAccount.get(this).library) return;
            gap(choices,18);
            choices.addView(label("多台设备读到了不同位置，选择要保留的进度",14,INK,true));
            for(java.util.Iterator<String> it=books.keys();it.hasNext();) {
                String id=it.next();
                if(journal.getBoolean("hidden:"+id,false)) continue;
                String title=ReaderNotes.label(books.getJSONObject(id).getString("name"),"阅读进度");
                gap(choices,8);
                choices.addView(button(title,false,()->{
                    if(working) return;
                    ProgressPanel.show(this,account,id,null);
                }),FULL,AUTO);
            }
        } catch(JSONException invalid) { message("请重新同步进度"); }
    }
}
