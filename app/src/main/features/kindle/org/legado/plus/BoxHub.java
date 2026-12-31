// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.Manifest;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import static org.legado.plus.Page.*;

/** The device picker belongs to the Kindle tab. Source assistance has its own pairing flow. */
final class BoxHub {
    private static final int SCAN=604, SHELF=606;
    private String requestedBook;
    private final HomeActivity host;
    private final BoxDiscovery discovery;
    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private int generation;
    private String status="";
    private TextView hint;

    BoxHub(HomeActivity host) {
        this.host=host;
        discovery=new BoxDiscovery(host);
    }

    void stop() { discovery.stop(); generation++; status=""; }
    void close() { stop(); io.shutdownNow(); }

    void render(LinearLayout body) {
        BoxClient current=BoxClient.selected(host);
        boolean saved=current!=null;
        LinearLayout card=host.column();
        int p=host.dp(17);
        card.setPadding(p,p,p,p);
        card.setBackground(host.fill(SOFT,20));
        LinearLayout row=host.row();
        row.addView(new Glyph(host,"Kindle",GREEN,24),host.dp(28),host.dp(34));
        host.gap(row,8);
        host.add(row,host.line(saved?current.name:"连接 Kindle",20,INK,true),0,AUTO,1);
        if(saved || !BoxClient.devices(host).isEmpty()) {
            TextView manage=host.button("切换设备",false,this::choose);
            manage.setPadding(host.dp(8),0,0,0);
            row.addView(manage);
        }
        card.addView(row);
        host.gap(card,6);
        hint=host.label(!status.isEmpty()?status:saved?"LegadoBox  ·  "+current.address:
                "在 Kindle 上打开 LegadoBox 工具箱，手机连接同一 Wi-Fi 后即可传书、查看笔记和遥控翻页。",14,GREEN,false);
        card.addView(hint);
        host.gap(card,16);
        LinearLayout actions=host.row();
        if(saved) {
            pairButtons(actions,"传书到 Kindle",()->open(current,BoxReadingActivity.SEND),
                    "遥控翻页",()->open(current,BoxReadingActivity.REMOTE));
        } else {
            pairButtons(actions,"扫码连接",this::scan,"输入地址",()->address(""));
        }
        card.addView(actions);
        body.addView(card);
        if(saved) {
            host.gap(body,12);
            LinearLayout tools=host.row();
            tile(tools,current,"书架","设备书架",BoxReadingActivity.SHELF);
            tile(tools,current,"read","笔记划线",BoxReadingActivity.NOTES);
            tile(tools,current,"rows","阅读统计",BoxReadingActivity.STATS);
            tile(tools,current,"发现","设备书源",BoxReadingActivity.SOURCES);
            body.addView(tools);
        } else {
            host.gap(body,10);
            TextView search=host.button("查找附近的工具箱",false,this::discover);
            search.setBackground(host.fill(WHITE,14));
            body.addView(search);
        }
    }

    private void pairButtons(LinearLayout row,String primary,Runnable first,String secondary,Runnable second) {
        host.add(row,host.button(primary,true,first),0,AUTO,1);
        host.gap(row,10);
        TextView next=host.button(secondary,false,second);
        next.setBackground(host.fill(WHITE,15));
        host.add(row,next,0,AUTO,1);
    }

    private void open(BoxClient client,int mode) {
        Intent intent=new Intent(host,BoxReadingActivity.class).putExtra("id",client.id).putExtra("mode",mode);
        if(mode==BoxReadingActivity.SHELF) host.startActivityForResult(intent,SHELF);
        else host.startActivity(intent);
    }

    // Activity results arrive before the host is resumed. Recheck the freshly
    // projected shelf, then let the normal reader handle sync and conflicts.
    void resumeReading(List<Books.Book> items) {
        if(requestedBook==null) return;
        String url=requestedBook;
        requestedBook=null;
        for(Books.Book book:items) {
            if(!book.cloud && book.id.equals(url)) {
                host.open(book);
                return;
            }
        }
        host.message("手机书架已变化，请重新选择");
    }

    private void tile(LinearLayout row,BoxClient device,String icon,String title,int mode) {
        LinearLayout cell=host.column();
        cell.setGravity(Gravity.CENTER);
        cell.setPadding(0,host.dp(10),0,host.dp(10));
        cell.addView(new Glyph(host,icon,GREEN,23),host.dp(30),host.dp(30));
        host.gap(cell,5);
        cell.addView(host.label(title,13,INK,true),AUTO,AUTO);
        host.action(cell,title,()->open(device,mode));
        host.add(row,cell,0,AUTO,1);
    }

    private void choose() {
        List<BoxClient> list=BoxClient.devices(host);
        String[] choices=new String[list.size()+3];
        int i=0;
        for(BoxClient device:list) choices[i++]=device.name+"  ·  "+device.address;
        choices[i++]="扫码连接";
        choices[i++]="输入地址";
        choices[i]="查找附近的工具箱";
        new AlertDialog.Builder(host).setTitle("切换设备").setItems(choices,(d,n)->{
            if(n==list.size()) scan();
            else if(n==list.size()+1) address("");
            else if(n==list.size()+2) discover();
            else deviceOptions(list.get(n));
        }).show();
    }

    private void deviceOptions(BoxClient device) {
        new AlertDialog.Builder(host).setTitle(device.name).setMessage(device.address)
                .setPositiveButton("连接",(d,n)->connect(device,"",""))
                .setNeutralButton("忘记设备",(d,n)->new AlertDialog.Builder(host).setTitle("忘记这台 Kindle？")
                        .setMessage("仅移除手机里的连接记录，书架和云端数据保持不变。")
                        .setPositiveButton("忘记",(v,i)->{ stop(); device.forget(); host.refreshBox(); })
                        .setNegativeButton("取消",null).show())
                .setNegativeButton("取消",null).show();
    }

    private void discover() {
        LinearLayout items=host.column();
        int p=host.dp(20);
        items.setPadding(p,p,p,p);
        TextView info=host.label("正在查找…",14,SUB,false);
        items.addView(info);
        android.widget.ScrollView scroll=new android.widget.ScrollView(host);
        scroll.addView(items);
        AlertDialog dialog=new AlertDialog.Builder(host).setTitle("附近的工具箱").setView(scroll)
                .setNegativeButton("取消",null).setPositiveButton("输入地址",(d,i)->address("")).show();
        dialog.setOnDismissListener(d->discovery.stop());
        discovery.start(new BoxDiscovery.Listener(){
            public void found(String name,String url) {
                if(!dialog.isShowing()) return;
                host.gap(items,8);
                items.addView(host.button(name+"\n"+url,false,()->{ dialog.dismiss(); submit(url); }));
            }
            public void done(String message) { info.setText(message); }
        });
    }

    private void scan() {
        if(host.checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED)
            host.requestPermissions(new String[]{Manifest.permission.CAMERA},SCAN);
        else host.startActivityForResult(new Intent(host,BoxScanActivity.class),SCAN);
    }

    void permission(int code,int[] grants) {
        if(code!=SCAN) return;
        if(grants.length>0 && grants[0]==PackageManager.PERMISSION_GRANTED) scan();
        else host.message("未授权相机，可选择输入地址");
    }

    boolean result(int code,int result,Intent data) {
        if(code==SHELF) {
            if(result==HomeActivity.RESULT_OK && data!=null) {
                String url=data.getStringExtra("original");
                if(url!=null && url.matches("local://[0-9a-f]{64}") &&
                        DavAccount.get(host).id.equals(data.getStringExtra("owner"))) requestedBook=url;
            }
            return true;
        }
        if(code!=SCAN) return false;
        if(result==HomeActivity.RESULT_OK && data!=null) {
            String text=data.getStringExtra(BoxScanActivity.EXTRA_QR_TEXT);
            BoxAddress parsed=parse(text);
            if(parsed==null) host.message("无法识别工具箱二维码");
            else new AlertDialog.Builder(host).setTitle("连接这台 Kindle？")
                    .setMessage(parsed.address+"\n请确认这是 Kindle 工具箱显示的地址。仅在可信 Wi-Fi 下使用 HTTP 连接。")
                    .setPositiveButton("连接",(d,i)->submit(text)).setNegativeButton("取消",null).show();
        }
        return true;
    }

    private BoxAddress parse(String raw) { return BoxAddress.parse(raw,host.getPackageName().endsWith(".lab")); }

    private void address(String value) {
        EditText field=new EditText(host);
        field.setHint("192.168.1.10:9527");
        field.setSingleLine();
        field.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
        field.setText(value);
        input(field,"输入工具箱地址","仅在可信 Wi-Fi 下使用，局域网连接采用 HTTP。",false,null);
    }

    private void pin(BoxClient target,String prompt) {
        EditText field=new EditText(host);
        field.setSingleLine();
        field.setHint("4 位验证码");
        field.setInputType(InputType.TYPE_CLASS_NUMBER|InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(4)});
        field.setSaveEnabled(false);
        input(field,target.name,prompt+"\n"+target.address,true,target);
    }

    private void input(EditText field,String title,String prompt,boolean pin,BoxClient target) {
        int p=host.dp(22);
        LinearLayout container=host.column();
        container.setPadding(p,0,p,0);
        container.addView(field);
        AlertDialog dialog=new AlertDialog.Builder(host).setTitle(title).setMessage(prompt)
                .setView(container).setPositiveButton("连接",null).setNegativeButton("取消",null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String text=field.getText().toString().trim();
            if(pin && !text.matches("[0-9]{4}")) { field.setError("请输入 4 位数字"); return; }
            if(!pin && parse(text)==null) { field.setError("请输入局域网 IPv4 地址和端口"); return; }
            dialog.dismiss();
            if(pin) connect(target,"",text);
            else submit(text);
        });
        field.requestFocus();
    }

    private void submit(String text) {
        BoxAddress addr=parse(text);
        if(addr==null) { host.message("请检查工具箱地址"); return; }
        connect(BoxClient.at(host,addr),addr.pair,"");
    }

    private void connect(BoxClient target,String pair,String pin) {
        run(()->{
            try {
                if(target.connect(pair,pin)) {
                    Runnable save=target.prepareSave();
                    return ()->{ save.run(); host.message("已连接 "+target.name); };
                }
            } catch(BoxClient.Problem e) {
                if(target.id.isEmpty() || (pair.isEmpty() && pin.isEmpty())) throw e;
                return ()->pin(target,e.getMessage());
            }
            return ()->pin(target,"请输入 Kindle 工具箱显示的 4 位验证码");
        });
    }

    private interface Work { Runnable run() throws Exception; }

    private void run(Work work) {
        int step=++generation;
        hint.setText(status="正在连接…");
        io.execute(()->{
            try {
                Runnable done=work.run();
                host.runOnUiThread(()->{
                    if(generation!=step) return;
                    status="";
                    done.run();
                    host.refreshBox();
                });
            } catch(Exception e) {
                host.runOnUiThread(()->{
                    if(generation==step) hint.setText(status=BoxClient.error(e));
                });
            }
        });
    }
}
