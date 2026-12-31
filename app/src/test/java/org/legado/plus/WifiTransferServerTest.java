// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static java.nio.charset.StandardCharsets.UTF_8;
import org.legado.plus.WifiTransferServer.Body;
import org.legado.plus.WifiTransferServer.Part;

/** Standalone loopback contract. No Android dependencies, storage or external network. */
public final class WifiTransferServerTest implements WifiTransferServer.Sink {
    private volatile List<String> received=List.of();
    private volatile boolean stopped;
    private final CountDownLatch pending=new CountDownLatch(1);
    private final CountDownLatch interrupted=new CountDownLatch(1);
    private int port;
    private String host;
    private String code;

    @Override public String receive(String kind,List<Part> parts,Body body) throws IOException {
        List<String> complete=new ArrayList<>();
        for(Part part:parts) {
            try(var in=body.open(part)) {
                complete.add(kind+"/"+part.name()+":"+new String(in.readAllBytes(),UTF_8));
                check(in.read()==-1);
            }
        }
        received=complete;
        return "ok";
    }
    @Override public void progress(String name,long read,long total) {
        check(0<=read && read<=total);
        if(name.equals("inflight.txt") && read==0) pending.countDown();
    }
    @Override public void finished(String name,boolean ok,String message) {
        if(name.equals("inflight.txt") && !ok) interrupted.countDown();
    }
    @Override public void stopped() { stopped=true; }
    private static void check(boolean yes) { if(!yes) throw new AssertionError(); }

    private String request(String route,String files,int length,String data) {
        return "POST /"+route+" HTTP/1.1\r\nHost: "+host+"\r\nOrigin: http://"+host+
                "\r\nX-Plus-Code: "+code+"\r\nX-Plus-Files: "+files+
                "\r\nContent-Length: "+length+"\r\n\r\n"+data;
    }
    private Socket connect() throws IOException {
        Socket s=new Socket("127.0.0.1",port);
        s.setSoTimeout(4000);
        return s;
    }
    private String expect(int status,String raw) throws IOException {
        try(Socket s=connect()) {
            s.getOutputStream().write(raw.getBytes(UTF_8));
            s.shutdownOutput();
            String reply=new String(s.getInputStream().readAllBytes(),UTF_8);
            if(!reply.startsWith("HTTP/1.1 "+status+" ")) throw new AssertionError(reply);
            return reply;
        }
    }
    private void run() throws Exception {
        Inet4Address loop=(Inet4Address)InetAddress.getByAddress(new byte[]{127,0,0,1});
        try(var server=new WifiTransferServer(loop,"hello".getBytes(UTF_8),this)) {
            server.start();
            port=URI.create(server.url).getPort();
            host="127.0.0.1:"+port;
            code=server.code;
            check(code.matches("[0-9]{6}"));
            check(expect(200,"GET / HTTP/1.1\r\nHost: "+host+"\r\n\r\n").endsWith("\r\n\r\nhello"));
            String pair=request("connect","",0,"");
            expect(403,pair.replace("Origin: http://"+host,"Origin: null"));
            expect(403,pair.replace("Host: "+host,"Host: invalid"));
            String wrong=pair.replace("Code: "+code,"Code: invalid");
            expect(403,wrong);
            expect(200,pair);
            expect(400,request("books","x.txt:5",4,"abcd"));
            expect(400,request("books","bad%2Fname.txt:4",4,"abcd"));
            expect(400,request("books","x.txt:4294967296",0,""));
            expect(422,request("books","cut.txt:11",11,"small"));
            check(received.isEmpty());
            try(Socket speculative=connect()) {
                expect(200,request("dictionary","%E6%B5%B7.ifo:3,a.idx:5,a.dict:2",10,"你好ABCD"));
                check(received.equals(List.of("dictionary/海.ifo:你","dictionary/a.idx:好AB","dictionary/a.dict:CD")));
                expect(200,request("fonts","a%2Bb.ttf:3",3,"xyz"));
                check(received.equals(List.of("fonts/a+b.ttf:xyz")));
            }
            expect(200,request("sources","demo.json:2",2,"{}"));
            try(Socket active=connect()) {
                active.getOutputStream().write(request("books","inflight.txt:12",12,"x").getBytes(UTF_8));
                check(pending.await(4,TimeUnit.SECONDS) && server.busy());
                expect(409,request("books","other.txt:2",2,"ok"));
                for(int n=0;n<4;n++) expect(403,wrong);
                expect(429,wrong);
                expect(429,pair);
                server.close();
                check(interrupted.await(4,TimeUnit.SECONDS));
            }
            check(!stopped && received.equals(List.of("sources/demo.json:{}")));
        }
    }
    public static void main(String[] args) throws Exception {
        new WifiTransferServerTest().run();
        System.out.println("PASS loopback pairing, part boundaries, interruption, retry, concurrency and shutdown");
    }
}
