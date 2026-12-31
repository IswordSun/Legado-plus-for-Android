// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

/** One foreground receive screen. No file browsing, downloads or persistent credentials. */
final class WifiTransferServer implements Closeable {
    record Part(String name,long size) {}
    interface Sink {
        String receive(String kind,List<Part> parts,Body body) throws IOException;
        void progress(String name,long read,long total);
        void finished(String name,boolean ok,String message);
        void stopped();
    }

    // Components are streamed in declaration order. Short reads must fail the
    // importer, never present a truncated upload as a perfectly good TXT.
    static final class Body {
        private final InputStream input;
        private final List<Part> parts;
        private final Sink sink;
        private final long total;
        private long read,last,remaining;
        private int index;

        Body(InputStream input,List<Part> parts,Sink sink,long total) {
            this.input=input;
            this.parts=parts;
            this.sink=sink;
            this.total=total;
        }
        InputStream open(Part part) throws IOException {
            if(remaining!=0 || index>=parts.size() || parts.get(index)!=part) throw new IOException();
            remaining=part.size();
            index++;
            return new InputStream() {
                private final int number=index;
                private final byte[] one=new byte[1];
                @Override public int read() throws IOException {
                    return read(one,0,1)==-1 ? -1 : one[0]&255;
                }
                @Override public int read(byte[] b,int off,int len) throws IOException {
                    if(number!=index || Thread.currentThread().isInterrupted()) throw new IOException();
                    if(len==0) return 0;
                    if(remaining==0) return -1;
                    int n=input.read(b,off,(int)Math.min(len,remaining));
                    if(n<=0) throw new EOFException();
                    read+=n;
                    remaining-=n;
                    long now=System.nanoTime();
                    if(read==total || now-last>250_000_000L) {
                        last=now;
                        sink.progress(parts.get(0).name(),read,total);
                    }
                    return n;
                }
            };
        }
    }

    static final class Rejected extends IOException {
        Rejected(String hint) { super(hint); }
    }
    private final byte[] page;
    private final Sink sink;
    private final ServerSocket listener;
    private final Set<Socket> peers=new HashSet<>();
    // Browsers often open an idle speculative connection before the upload.
    private final ThreadPoolExecutor workers=new ThreadPoolExecutor(0,4,10,TimeUnit.SECONDS,
            new SynchronousQueue<>(),new ThreadPoolExecutor.AbortPolicy());
    private final AtomicBoolean uploading=new AtomicBoolean();
    private final String host;
    final String url,code;
    private int failures;
    private long unlock;

    WifiTransferServer(Inet4Address ip,byte[] page,Sink sink) throws IOException {
        if(ip.isAnyLocalAddress() || ip.isMulticastAddress()) throw new IOException();
        this.page=page;
        this.sink=sink;
        code=String.format(Locale.ROOT,"%06d",new SecureRandom().nextInt(1_000_000));
        listener=new ServerSocket();
        try { listener.bind(new InetSocketAddress(ip,0),4); }
        catch(IOException | RuntimeException e) { close(); throw e; }
        host=ip.getHostAddress()+":"+listener.getLocalPort();
        url="http://"+host;
    }

    void start() { new Thread(this::listen,"wifi-books").start(); }
    boolean busy() { return uploading.get(); }

    private void listen() {
        try {
            while(!listener.isClosed()) {
                Socket socket=listener.accept();
                synchronized(peers) {
                    if(listener.isClosed()) { socket.close(); return; }
                    peers.add(socket);
                    try { workers.execute(()->serve(socket)); }
                    catch(java.util.concurrent.RejectedExecutionException full) {
                        peers.remove(socket);
                        socket.close();
                    }
                }
            }
        } catch(IOException failed) {
            if(!listener.isClosed()) { close(); sink.stopped(); }
        }
    }
    @Override public void close() {
        try { listener.close(); } catch(IOException ignored) {}
        workers.shutdownNow();
        synchronized(peers) {
            for(Socket socket:peers) try { socket.close(); } catch(IOException ignored) {}
        }
    }

    private synchronized int authorize(String pin) {
        long now=System.nanoTime();
        if(failures>=5) {
            if(now-unlock<0) return 429;
            failures=0;
        }
        if(code.equals(pin)) { failures=0; return 200; }
        if(++failures==5) {
            unlock=now+30_000_000_000L;
            return 429;
        }
        return 403;
    }

    private void serve(Socket socket) {
        try(Socket peer=socket) {
            peer.setSoTimeout(6000);
            InputStream in=new BufferedInputStream(peer.getInputStream(),65536);
            OutputStream out=peer.getOutputStream();
            try {
                String[] lines=headers(in);
                Map<String,String> h=new HashMap<>();
                for(int i=1;i<lines.length;i++) {
                    int colon=lines[i].indexOf(':');
                    if(colon<=0) throw new IllegalArgumentException();
                    String key=lines[i].substring(0,colon).toLowerCase(Locale.ROOT);
                    if(!key.matches("[a-z0-9-]+") || h.put(key,lines[i].substring(colon+1).trim())!=null)
                        throw new IllegalArgumentException();
                }
                if(!host.equals(h.get("host")) || !url.equals(h.getOrDefault("origin",url))
                        || h.containsKey("transfer-encoding") || h.containsKey("content-encoding")) {
                    text(out,403,"请在手机显示的地址打开网页");
                    return;
                }
                if(lines[0].equals("GET / HTTP/1.1")) {
                    reply(out,200,"text/html",page);
                    return;
                }
                if(!lines[0].matches("POST /(connect|books|fonts|dictionary|sources) HTTP/1\\.1")) {
                    text(out,404,"页面不存在");
                    return;
                }
                int auth=authorize(h.get("x-plus-code"));
                if(auth!=200) {
                    text(out,auth,auth==429?"请在 30 秒后重试":"访问码不正确或已失效");
                    return;
                }
                String kind=lines[0].substring(6,lines[0].lastIndexOf(' '));
                if(kind.equals("connect")) { text(out,200,"连接成功"); return; }
                long length=length(h.get("content-length"));
                List<Part> parts=parts(h.get("x-plus-files"),length);
                if(!uploading.compareAndSet(false,true)) { text(out,409,"手机正在接收另一份文件，请稍后重试"); return; }
                String name=parts.get(0).name();
                try {
                    peer.setSoTimeout(30000);
                    if("100-continue".equalsIgnoreCase(h.get("expect")))
                        out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(US_ASCII));
                    sink.progress(name,0,length);
                    Body body=new Body(in,parts,sink,length);
                    String message;
                    try {
                        message=sink.receive(kind,parts,body);
                        if(body.read!=length || body.index!=parts.size()) throw new IOException();
                    } catch(IOException | RuntimeException failed) {
                        String hint=failed instanceof Rejected ? failed.getMessage() :
                                "传输或导入失败，请检查文件和手机剩余空间";
                        sink.finished(name,false,hint);
                        text(out,422,hint);
                        return;
                    }
                    sink.finished(name,true,message);
                    text(out,200,message);
                } finally { uploading.set(false); }
            } catch(IllegalArgumentException invalid) { text(out,400,"文件名、大小或请求格式不正确"); }
        } catch(IOException disconnected) {
            // Disconnects are local to one request. The next file can still be received.
        } finally { synchronized(peers) { peers.remove(socket); } }
    }

    private static String[] headers(InputStream in) throws IOException {
        byte[] bytes=new byte[12288];
        long start=System.nanoTime();
        for(int n=0;n<bytes.length;n++) {
            int b=in.read();
            if(b<0) throw new EOFException();
            if(b>126 || (b<32 && b!=10 && b!=13 && b!=9) || System.nanoTime()-start>8_000_000_000L)
                throw new IllegalArgumentException();
            bytes[n]=(byte)b;
            if(n>=3 && b==10 && bytes[n-1]==13 && bytes[n-2]==10 && bytes[n-3]==13)
                return new String(bytes,0,n-3,US_ASCII).split("\r\n");
        }
        throw new IllegalArgumentException();
    }
    private static long length(String value) {
        if(value==null || !value.matches("[0-9]{1,10}")) throw new IllegalArgumentException();
        return Long.parseLong(value);
    }
    private static List<Part> parts(String raw,long total) throws IOException {
        if(raw==null || raw.length()>4096 || total<=0 || total>0xffffffffL) throw new IllegalArgumentException();
        List<Part> items=new ArrayList<>();
        long sum=0;
        for(String field:raw.split(",",-1)) {
            int sep=field.indexOf(':');
            if(sep<1 || items.size()>=4) throw new IllegalArgumentException();
            String name=URLDecoder.decode(field.substring(0,sep),"UTF-8").trim();
            if(name.isEmpty() || name.startsWith(".") || name.contains("/") || name.contains("\\")
                    || name.getBytes(UTF_8).length>255 || name.indexOf('\ufffd')>=0
                    || name.codePoints().anyMatch(c->Character.isISOControl(c) || Character.getType(c)==Character.FORMAT))
                throw new IllegalArgumentException();
            long size=length(field.substring(sep+1));
            sum+=size;
            items.add(new Part(name,size));
        }
        if(sum!=total) throw new IllegalArgumentException();
        return items;
    }
    private static void text(OutputStream out,int status,String message) throws IOException {
        reply(out,status,"text/plain",message.getBytes(UTF_8));
    }
    private static void reply(OutputStream out,int status,String type,byte[] bytes) throws IOException {
        String headers="HTTP/1.1 "+status+(status==200?" OK":" Error")+"\r\nConnection: close\r\n"+
                "Cache-Control: no-store\r\nContent-Type: "+type+"; charset=utf-8\r\n"+
                "X-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\n"+
                "Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; "+
                "connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'\r\n"+
                "Content-Length: "+bytes.length+"\r\n\r\n";
        out.write(headers.getBytes(US_ASCII));
        out.write(bytes);
    }
}
