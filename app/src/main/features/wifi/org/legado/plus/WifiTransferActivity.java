// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** LAN imports exist only while this non-exported, visible page is open. */
public final class WifiTransferActivity extends Page {
    private final Handler main=new Handler(Looper.getMainLooper());
    private LinearLayout content,history;
    private TextView status,heading,stop;
    private ProgressBar bar;
    private AlertDialog review;
    private int epoch,received;
    private WifiTransferServer server;
    private ConnectivityManager.NetworkCallback watcher;
    private final Runnable idle=()->{
        if(server!=null && server.busy()) armTimer();
        else offline("长时间没有传输，接收已暂停",false);
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root=root(),top=row();
        top.setPadding(dp(8),dp(4),dp(16),dp(4));
        tool(top,"back","返回",this::onBackPressed);
        add(top,label("Wi-Fi 传书",21,INK,true),0,AUTO,1);
        root.addView(top,FULL,AUTO);
        ScrollView scroll=new ScrollView(this);
        content=column();
        content.setPadding(dp(20),dp(8),dp(20),dp(16));
        scroll.addView(content,FULL,AUTO);
        add(root,scroll,FULL,0,1);
        stop=button("停止接收",false,this::onBackPressed);
        LinearLayout.LayoutParams footer=new LinearLayout.LayoutParams(FULL,AUTO);
        footer.setMargins(dp(20),dp(8),dp(20),dp(16));
        root.addView(stop,footer);
    }

    @Override protected void onStart() {
        super.onStart();
        startReceiver();
    }
    @Override protected void onStop() {
        stopReceiver();
        super.onStop();
    }
    @Override public void onBackPressed() {
        if(server==null || !server.busy()) { finish(); return; }
        new AlertDialog.Builder(this,dialogTheme).setTitle("停止接收？")
                .setMessage("当前传输将中断，已导入的文件会保留。")
                .setNegativeButton("继续接收",null).setPositiveButton("停止",(d,b)->finish()).show();
    }
    private void stopReceiver() {
        epoch++;
        stop.setVisibility(View.GONE);
        if(review!=null) { review.dismiss(); review=null; }
        main.removeCallbacks(idle);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if(server!=null) { server.close(); server=null; }
        if(watcher!=null) {
            try { getSystemService(ConnectivityManager.class).unregisterNetworkCallback(watcher); }
            catch(RuntimeException ignored) {}
            watcher=null;
        }
        content.removeAllViews();
    }
    private void armTimer() {
        main.removeCallbacks(idle);
        main.postDelayed(idle,15*60_000L);
    }
    private void offline(String reason,boolean wifi) {
        stopReceiver();
        gap(content,26);
        content.addView(new Glyph(this,"wifi",GREEN,36),dp(48),dp(48));
        gap(content,12);
        content.addView(label(reason,19,INK,true));
        gap(content,12);
        if(received>0) {
            content.addView(label("已接收 "+received+" 项，已导入的内容会保留。",15,INK,false));
            gap(content,8);
        }
        content.addView(label("让两台设备连接同一个可信的 Wi-Fi，再重新开启接收。",15,SUB,false));
        gap(content,24);
        content.addView(button("重新开启",true,this::startReceiver),FULL,AUTO);
        if(wifi) {
            gap(content,12);
            content.addView(button("打开 Wi-Fi 设置",false,()->{
                try { startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)); }
                catch(RuntimeException unavailable) { message("请在系统设置中连接 Wi-Fi"); }
            }),FULL,AUTO);
        }
    }

    private record Route(Network network,Inet4Address address) {}
    @SuppressWarnings("deprecation")
    private Route route() throws IOException {
        if(Entry.TRANSFER_LOOPBACK)
            return new Route(null,(Inet4Address)InetAddress.getByAddress(new byte[]{127,0,0,1}));
        ConnectivityManager cm=getSystemService(ConnectivityManager.class);
        for(Network network:cm.getAllNetworks()) {
            NetworkCapabilities caps=cm.getNetworkCapabilities(network);
            if(caps==null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue;
            LinkProperties links=cm.getLinkProperties(network);
            if(links==null) continue;
            for(LinkAddress link:links.getLinkAddresses()) {
                if(link.getAddress() instanceof Inet4Address ip && ip.isSiteLocalAddress())
                    return new Route(network,ip);
            }
        }
        return null;
    }
    // The listening socket can close before the connectivity callback fires.
    // In either order offer the same recovery path, once per session.
    private void disconnected(int id) {
        main.post(()->{ if(epoch==id) offline("接收已停止，请检查 Wi-Fi 连接",true); });
    }
    private void watch(Route route,int id) {
        if(route.network()==null) return;
        watcher=new ConnectivityManager.NetworkCallback() {
            private void changed(Network network) {
                if(route.network().equals(network)) disconnected(id);
            }
            @Override public void onLost(Network network) { changed(network); }
            @Override public void onLinkPropertiesChanged(Network network,LinkProperties links) {
                for(LinkAddress link:links.getLinkAddresses()) if(route.address().equals(link.getAddress())) return;
                changed(network);
            }
        };
        ConnectivityManager cm=getSystemService(ConnectivityManager.class);
        cm.registerNetworkCallback(
                new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),watcher);
        LinkProperties links=cm.getLinkProperties(route.network());
        if(links==null) disconnected(id);
        else watcher.onLinkPropertiesChanged(route.network(),links);
    }

    private void startReceiver() {
        stopReceiver();
        received=0;
        int id=epoch;
        content.addView(label("正在检查 Wi-Fi 连接…",16,SUB,false));
        new Thread(()->{
            WifiTransferServer pending=null;
            try {
                Route route=route();
                if(route==null) {
                    main.post(()->{ if(id==epoch) offline("未找到可用的 Wi-Fi 局域网",true); });
                    return;
                }
                ByteArrayOutputStream page=new ByteArrayOutputStream();
                try(InputStream in=getAssets().open("wifi-transfer.html")) {
                    byte[] buf=new byte[8192];
                    for(int n;(n=in.read(buf))!=-1;) page.write(buf,0,n);
                }
                pending=new WifiTransferServer(route.address(),page.toByteArray(),new Receiver(id));
                WifiTransferServer ready=pending;
                Bitmap qr=qr(ready.url);
                main.post(()->{
                    if(id!=epoch || isFinishing()) { ready.close(); return; }
                    server=ready;
                    try { watch(route,id); }
                    catch(RuntimeException failed) { offline("无法监听 Wi-Fi 连接",true); return; }
                    show(qr);
                    ready.start();
                });
            } catch(IOException | RuntimeException | com.google.zxing.WriterException failed) {
                if(pending!=null) pending.close();
                main.post(()->{ if(id==epoch) offline("无法开启接收，请检查局域网权限",true); });
            }
        },"wifi-start").start();
    }
    private static Bitmap qr(String url) throws com.google.zxing.WriterException {
        BitMatrix matrix=new QRCodeWriter().encode(url,BarcodeFormat.QR_CODE,360,360);
        int size=matrix.getWidth();
        int[] pixels=new int[size*size];
        for(int y=0;y<size;y++) for(int x=0;x<size;x++)
            pixels[y*size+x]=matrix.get(x,y)?Color.BLACK:Color.WHITE;
        return Bitmap.createBitmap(pixels,size,size,Bitmap.Config.RGB_565);
    }
    private void show(Bitmap qr) {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        armTimer();
        content.removeAllViews();
        TextView tip=label("在同一 Wi-Fi 下，用电脑浏览器打开下方地址，或用另一台手机扫码。",15,SUB,false);
        tip.setLineSpacing(dp(3),1);
        content.addView(tip,FULL,AUTO);
        gap(content,16);
        LinearLayout card=column();
        card.setPadding(dp(16),dp(16),dp(16),dp(14));
        card.setBackground(fill(SOFT,22));
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        ImageView image=new ImageView(this);
        image.setImageBitmap(qr);
        image.setContentDescription("传书网址二维码");
        card.addView(image,dp(142),dp(142));
        gap(card,10);
        final String url=server.url;
        TextView address=label(url,17,GREEN,true);
        address.setGravity(Gravity.CENTER);
        address.setMinimumHeight(dp(40));
        action(address,null,()->{
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("传书网址",url));
            if(android.os.Build.VERSION.SDK_INT<33) message("已复制网址");
        });
        card.addView(address,FULL,AUTO);
        gap(card,6);
        rule(card);
        gap(card,12);
        LinearLayout code=row();
        code.setGravity(Gravity.CENTER);
        code.addView(label("访问码",14,SUB,false));
        gap(code,14);
        TextView pin=label(server.code,27,INK,true);
        pin.setLetterSpacing(.12f);
        code.addView(pin);
        card.addView(code,FULL,AUTO);
        content.addView(card,FULL,AUTO);
        gap(content,12);
        content.addView(label("点网址可复制。仅在可信网络使用，离开此页或闲置 15 分钟后停止接收。",13,SUB,false));
        gap(content,20);
        heading=label("等待接收",17,INK,true);
        content.addView(heading);
        gap(content,6);
        status=label("书籍自动入架，书源需确认。字体和词典可在「我的」中使用。",14,SUB,false);
        content.addView(status,FULL,AUTO);
        bar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(GREEN));
        bar.setVisibility(View.GONE);
        content.addView(bar,FULL,dp(16));
        history=column();
        content.addView(history,FULL,AUTO);
        stop.setVisibility(View.VISIBLE);
    }

    private final class SourceRows extends ArrayAdapter<Sources.Item> {
        SourceRows(List<Sources.Item> items) { super(WifiTransferActivity.this,0,items); }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int index) { return false; }
        @Override public View getView(int index,View old,android.view.ViewGroup parent) {
            Sources.Item item=getItem(index);
            LinearLayout row=column();
            row.setPadding(0,dp(8),0,dp(8));
            row.addView(line(item.name,15,INK,true));
            TextView url=label(item.url,13,SUB,false);
            url.setMaxLines(3);
            url.setEllipsize(android.text.TextUtils.TruncateAt.END);
            row.addView(url);
            return row;
        }
    }

    private final class Receiver implements WifiTransferServer.Sink {
        private final int id;
        Receiver(int id) { this.id=id; }
        public String receive(String kind,List<WifiTransferServer.Part> parts,WifiTransferServer.Body body)
                throws IOException {
            return WifiImports.receive(getApplicationContext(),kind,parts,body,this::reviewSources);
        }
        private boolean reviewSources(Sources.Preview preview) throws IOException {
            CompletableFuture<Boolean> answer=new CompletableFuture<>();
            main.post(()->{
                if(epoch!=id || isFinishing() || answer.isDone()) { answer.complete(false); return; }
                heading.setText("请在手机确认书源");
                LinearLayout panel=column();
                panel.setPadding(dp(20),dp(12),dp(20),dp(8));
                panel.addView(label("新增 "+preview.added+"   ·   更新 "+preview.updated+
                        "   ·   未变 "+preview.unchanged,15,GREEN,true));
                gap(panel,8);
                DavAccount account=DavAccount.get(WifiTransferActivity.this);
                String notice=(preview.updated>0?"将覆盖同网址的已有规则。":"")+
                        (!account.id.isEmpty() && account.sources?"书源会同步至 WebDAV。":"")+
                        "书源可能含脚本。请确认来源可信且不含账号凭据。";
                panel.addView(label(notice,14,SUB,false));
                ListView names=new ListView(WifiTransferActivity.this);
                names.setAdapter(new SourceRows(preview.items));
                panel.addView(names,FULL,Math.min(dp(260),getResources().getDisplayMetrics().heightPixels/3));
                review=new AlertDialog.Builder(WifiTransferActivity.this,dialogTheme)
                        .setTitle("导入书源").setView(panel)
                        .setNegativeButton("取消",null)
                        .setPositiveButton(preview.updated>0?"确认覆盖":"确认导入",(d,b)->answer.complete(true))
                        .setOnDismissListener(d->{
                            answer.complete(false);
                            if(review==d) review=null;
                        }).show();
            });
            try {
                return answer.get(2,TimeUnit.MINUTES);
            } catch(InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new IOException(stopped);
            } catch(java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException timeout) {
                return false;
            } finally {
                answer.complete(false);
                main.post(()->{ if(epoch==id && review!=null) review.dismiss(); });
            }
        }
        public void progress(String name,long read,long total) {
            int percent=(int)(read*100/total);
            main.post(()->{
                if(epoch!=id) return;
                heading.setText(percent==100?"正在导入":"正在接收  "+percent+"%");
                status.setText(name);
                bar.setVisibility(View.VISIBLE);
                bar.setProgress(percent);
            });
        }
        public void finished(String name,boolean ok,String message) {
            main.post(()->{
                if(epoch!=id) return;
                armTimer();
                if(ok) received++;
                heading.setText("已接收 "+received+" 项");
                bar.setVisibility(View.GONE);
                status.setText("可继续发送，最近记录如下");
                LinearLayout item=column();
                item.setPadding(0,dp(10),0,0);
                item.addView(line(name,15,INK,false),FULL,AUTO);
                gap(item,3);
                item.addView(label(message,13,ok?GREEN:ERROR,false),FULL,AUTO);
                history.addView(item,0,new LinearLayout.LayoutParams(FULL,AUTO));
                if(history.getChildCount()>8) history.removeViewAt(8);
            });
        }
        public void stopped() {
            disconnected(id);
        }
    }
}
