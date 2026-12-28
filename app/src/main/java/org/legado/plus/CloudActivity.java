// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.*;
import android.app.AlertDialog;
import org.json.*;

public final class CloudActivity extends Page {
    private EditText url,user,password;
    private Switch automatic,library,annotations,stats,groups,sources;
    private TextView status,save,disconnect,test;
    private LinearLayout choices;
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
        ScrollView scroll=new ScrollView(this);
        add(root,scroll,FULL,0,1);
        LinearLayout body=column();
        body.setPadding(dp(20),dp(18),dp(20),dp(24));
        scroll.addView(body);
        status=label(DavAccount.prefs(this).getString("status",a.id.isEmpty() ?
            "填写 Kindle 上的 WebDAV 地址和账号，即可共用书架。":"等待同步"),15,GREEN,true);
        status.setBackground(fill(SOFT,16));
        status.setPadding(dp(16),dp(14),dp(16),dp(14));
        body.addView(status,FULL,AUTO);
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
        gap(body,16);
        LinearLayout options=column();
        options.setPadding(dp(16),dp(3),dp(16),dp(3));
        options.setBackground(fill(WHITE,16));
        body.addView(options,FULL,AUTO);
        automatic=toggle(options,"自动同步",a.auto);
        rule(options);
        library=toggle(options,"书架和阅读进度",a.library);
        rule(options);
        groups=toggle(options,"书架分组和置顶",a.groups);
        rule(options);
        annotations=toggle(options,"书签和笔记",a.annotations);
        rule(options);
        stats=toggle(options,"阅读统计",a.stats);
        rule(options);
        sources=toggle(options,"书源规则",a.sources);
        gap(body,12);
        TextView help=label("书架同步包含自定义封面，仅传灰度缩略图。开启自动同步和书架同步后，本地 TXT、EPUB、MOBI 和 AZW3 原文件也会上传。云端书打开时暂存，点阅读页顶部的下载图标可离线保留。分组和置顶可单独同步，内置试读的归组和置顶仅在本机保留。开启阅读统计后，将同步本机历次阅读的书名、日期和时长，内置试读仅在本机统计。书源规则默认关闭，开启后会同步完整规则、启停和删除操作。请检查规则中是否含有私密信息。",13,SUB,false);
        help.setLineSpacing(dp(3),1);
        body.addView(help);
        gap(body,18);
        LinearLayout actions=row();
        test=button("测试连接",false,()->submit(true));
        save=button(a.id.isEmpty()?"连接并同步":"立即同步",true,()->submit(false));
        android.widget.CompoundButton.OnCheckedChangeListener changed=(view,value)->save.setText("保存并同步");
        library.setOnCheckedChangeListener(changed);
        annotations.setOnCheckedChangeListener(changed);
        automatic.setOnCheckedChangeListener(changed);
        stats.setOnCheckedChangeListener(changed);
        groups.setOnCheckedChangeListener(changed);
        sources.setOnCheckedChangeListener(changed);
        add(actions,test,0,AUTO,1);
        gap(actions,10);
        add(actions,save,0,AUTO,1);
        body.addView(actions,FULL,AUTO);
        choices=column();
        body.addView(choices);
        conflicts();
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
    private void busy(boolean value) {
        working=value;
        for(View item:new View[]{save,test,disconnect,user,url,password,automatic,library,annotations,stats,groups,sources}) item.setEnabled(!value);
        if(value) { status.setText("正在同步…"); save.setText("同步中…"); }
    }
    private void submit(boolean check) {
        if(working) return;
        if(!check && !library.isChecked() && !annotations.isChecked() && !stats.isChecked() && !groups.isChecked() && !sources.isChecked()) { message("请至少选择一项同步内容"); return; }
        String address=url.getText().toString().trim();
        Runnable send=()->{
            busy(true);
            if(check) {
                save.setText("立即同步");
                status.setText("正在测试连接…");
                Sync.probe(this,address,user.getText().toString(),password.getText().toString(),(b,s,ok)->{
                    if(isDestroyed()) return;
                    busy(false);
                    status.setText(s);
                    status.setTextColor(ok?GREEN:0xff9d3a26);
                    save.setText(DavAccount.get(this).id.isEmpty()?"连接并同步":"立即同步");
                    message(s);
                });
                return;
            }
            Sync.configure(this,address,user.getText().toString(),password.getText().toString(),
                automatic.isChecked(),library.isChecked(),annotations.isChecked(),stats.isChecked(),groups.isChecked(),sources.isChecked(),this::complete);
        };
        if(address.startsWith("http://")) new AlertDialog.Builder(this).setTitle("确认使用局域网 HTTP？")
            .setMessage("账号、密码和同步数据将以明文传输。请仅在可信局域网使用，建议使用 HTTPS。")
            .setNegativeButton("取消",null).setPositiveButton("继续",(d,i)->send.run()).show();
        else send.run();
    }
    private void complete(Books.Book ignored,String text,boolean ok) {
        if(isDestroyed() || isFinishing()) return;
        busy(false);
        status.setText(text);
        status.setTextColor(ok?GREEN:0xff9d3a26);
        if(!DavAccount.get(this).id.isEmpty()) {
            disconnect.setVisibility(View.VISIBLE);
            if(ok) password.setText("");
            password.setHint("已保存，留空沿用");
        }
        save.setText(ok?"立即同步":"重新同步");
        message(text);
        conflicts();
    }
    private void conflicts() {
        choices.removeAllViews();
        try {
            String account=DavAccount.get(this).id;
            JSONObject books=new JSONObject(CloudShelf.journal(this,account).getString("conflicts","{}"));
            if(books.length()==0 || !DavAccount.get(this).library) return;
            gap(choices,18);
            choices.addView(label("多台设备读到了不同位置，选择要保留的进度",14,INK,true));
            for(java.util.Iterator<String> it=books.keys();it.hasNext();) {
                String id=it.next();
                JSONObject row=books.getJSONObject(id),pos=row.getJSONObject("positions");
                String title=row.getString("name");
                JSONArray keys=pos.names();
                String[] labels=new String[keys.length()];
                for(int i=0;i<labels.length;i++) {
                    JSONObject item=pos.getJSONObject(keys.getString(i));
                    String path=item.getString("chapter"), sample=item.getString("context").trim();
                    String label=path.matches("local://[a-f0-9]{64}/[0-9]{1,5}") ?
                        "第 "+(Integer.parseInt(path.substring(path.lastIndexOf('/')+1))+1)+" 章" : "进度 "+(i+1);
                    labels[i]=label+" · "+(sample.isEmpty() ? item.getInt("offset")==0?
                        "章首":"位置 "+item.getInt("offset") : sample);
                }
                gap(choices,8);
                choices.addView(button(title,false,()->{
                    if(working) return;
                    new AlertDialog.Builder(this).setTitle(title).setItems(labels,(d,i)->{
                        try {
                            Sync.resolve(this,id,pos,keys.getString(i));
                            busy(true);
                            Sync.now(this,this::complete);
                        } catch(JSONException e) { message("进度已更新，请重新同步"); }
                    }).setNegativeButton("取消",null).show();
                }),FULL,AUTO);
            }
        } catch(JSONException | NumberFormatException invalid) { message("请重新同步进度"); }
    }
}
