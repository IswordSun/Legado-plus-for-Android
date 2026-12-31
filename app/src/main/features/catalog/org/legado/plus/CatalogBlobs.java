// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.webkit.WebView;
import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import java.io.*;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.concurrent.*;
import org.json.JSONArray;
import org.json.JSONException;

/** Page-local files. The importer requests one slice at a time, only after confirmation. */
final class CatalogBlobs {
    private static final int CHUNK=128*1024;
    record File(String id,long size,int page) {}
    private final CatalogActivity host;
    private final String origin;
    private final CatalogTransfers transfers;
    private JavaScriptReplyProxy channel;
    private int page,sequence;
    private Slice pending;
    private boolean closed;

    CatalogBlobs(CatalogActivity host,String origin,CatalogTransfers transfers) {
        this.host=host;
        this.origin=origin;
        this.transfers=transfers;
    }

    void bind(WebView web) {
        if(!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)) return;
        var sites=Collections.singleton(origin);
        WebViewCompat.addWebMessageListener(web,"legadoBookFile",sites,(view,message,source,main,reply)->{
            if(closed || !main || view!=web) return;
            try {
                if(!OnlineRequest.sameOrigin(origin,source.toString())) return;
                if(message.getType()==WebMessageCompat.TYPE_ARRAY_BUFFER) {
                    if(reply==channel && pending!=null) pending.accept(message.getArrayBuffer());
                    return;
                }
                String data=message.getData();
                if(data==null || data.length()>4096) return;
                if(data.equals("ready")) { channel=reply; return; }
                if(reply!=channel) return;
                if(data.equals("duplicate")) { host.message("已在待下载列表"); return; }
                if(data.equals("expired")) { host.message("文件已失效，请在站内重新生成"); return; }
                JSONArray fields=new JSONArray(data);
                String id=fields.getString(0);
                if(!local(id)) return;
                long size=fields.getLong(1);
                String mime=fields.getString(3);
                if(size<=0 || size>0xffffffffL || !CatalogDownload.bookContent(mime)) {
                    drop(id);
                    host.message("请选择非空且小于 4 GiB 的图书文件");
                    return;
                }
                URL site=new URL(origin);
                String name;
                try {
                    name=CatalogAttachment.resolve(site,null,fields.getString(2),mime);
                } catch(IOException invalid) {
                    drop(id);
                    throw invalid;
                }
                transfers.proposeBlob(new File(id,size,page),site,name);
            } catch(IOException|JSONException invalid) {
                host.message("无法识别网页生成的文件格式");
            }
        });
        WebViewCompat.addDocumentStartJavaScript(web,SCRIPT,sites);
    }

    private boolean local(String id) {
        return id.startsWith("blob:") && id.length()<1024 &&
                id.regionMatches(true,5,origin+"/",0,origin.length()+1);
    }

    // DownloadListener also covers a script clicking a detached download anchor.
    void offer(String link,String name) {
        if(!closed && channel!=null && local(link))
            send(new JSONArray().put("offer").put(link).put(name));
        else host.message("当前页面无法读取该临时文件");
    }

    private void send(JSONArray command) {
        if(channel==null) return;
        try {
            channel.postMessage(command.toString());
        } catch(IllegalStateException detached) {
            channel=null;
            if(pending!=null) pending.abort();
        }
    }

    private void drop(String id) { send(new JSONArray().put("drop").put(id)); }

    void release(File file) {
        if(file!=null && file.page==page) drop(file.id);
    }

    void reset(boolean closing) {
        closed=closing;
        page++;
        channel=null;
        if(pending!=null) pending.abort();
        pending=null;
    }

    private static final class Slice {
        final int length;
        final CompletableFuture<ByteBuffer> bytes=new CompletableFuture<>();
        int serial;
        Slice(int length) { this.length=length; }
        void abort() { bytes.completeExceptionally(new IOException()); }
        void accept(byte[] part) {
            if(part==null || part.length<4) return;
            ByteBuffer buffer=ByteBuffer.wrap(part);
            if(buffer.getInt()!=serial) return;
            if(buffer.remaining()!=length) abort();
            else bytes.complete(buffer);
        }
    }

    private void request(File file,long offset,Slice slice) {
        if(closed || file.page!=page || channel==null || slice.bytes.isDone()) {
            slice.abort();
            return;
        }
        pending=slice;
        slice.serial=++sequence;
        send(new JSONArray().put("read").put(file.id).put(offset).put(slice.length).put(slice.serial));
    }

    InputStream open(File file) {
        return new InputStream() {
            private ByteBuffer available=ByteBuffer.allocate(0);
            private long position;
            private volatile Slice waiting;
            private volatile boolean stopped;

            private void pull() throws IOException {
                Slice slice=new Slice((int)Math.min(CHUNK,file.size-position));
                waiting=slice;
                if(stopped) throw new InterruptedIOException();
                long offset=position;
                host.runOnUiThread(()->request(file,offset,slice));
                try {
                    available=slice.bytes.get(20,TimeUnit.SECONDS);
                } catch(InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException();
                } catch(ExecutionException|TimeoutException unavailable) {
                    throw new IOException("临时文件已失效");
                } finally {
                    waiting=null;
                    host.runOnUiThread(()->{ if(pending==slice) pending=null; });
                }
            }

            @Override public int read(byte[] b,int off,int len) throws IOException {
                if(stopped) throw new InterruptedIOException();
                if(len==0) return 0;
                if(position==file.size) return -1;
                if(!available.hasRemaining()) pull();
                int n=Math.min(available.remaining(),len);
                available.get(b,off,n);
                position+=n;
                return n;
            }

            @Override public int read() throws IOException {
                byte[] b=new byte[1];
                return read(b,0,1)<0?-1:b[0]&255;
            }

            @Override public void close() {
                stopped=true;
                Slice slice=waiting;
                if(slice!=null) slice.abort();
            }
        };
    }

    // Resolve only object URLs owned by this top-level page. Keep Blob references in
    // the browser and copy bytes only in response to a bounded read by the importer.
    private static final String SCRIPT="""
        (() => {
          if (window !== window.top || !window.legadoBookFile) return;
          const bridge=window.legadoBookFile, files=new Map();
          const local=id => typeof id === 'string' && id.startsWith('blob:'+location.origin+'/');
          async function offer(id,name) {
            if (!local(id) || files.size>=51) return;
            if (files.has(id)) { bridge.postMessage('duplicate'); return; }
            files.set(id,null);
            try {
              const response=await fetch(id);
              if (!response.ok) throw Error();
              const file=await response.blob();
              if (!files.has(id)) return;
              files.set(id,file);
              bridge.postMessage(JSON.stringify([id,file.size,(name||'').slice(0,250),file.type]));
            } catch {
              files.delete(id);
              bridge.postMessage('expired');
            }
          }
          bridge.onmessage=async event => {
            const [op,id,offset,length,serial]=JSON.parse(event.data);
            if (!local(id)) return;
            if (op==='offer') { offer(id,offset); return; }
            if (op==='drop') { files.delete(id); return; }
            if (op!=='read' || length<1 || length>131072) return;
            const packet=new Uint8Array(4+length);
            new DataView(packet.buffer).setInt32(0,serial);
            try {
              const block=await files.get(id).slice(offset,offset+length).arrayBuffer();
              if (block.byteLength!==length) throw Error();
              packet.set(new Uint8Array(block),4);
              bridge.postMessage(packet.buffer);
            } catch {
              bridge.postMessage(packet.buffer.slice(0,4));
            }
          };
          window.addEventListener('click',event=>{
            if (event.defaultPrevented || event.button!==0) return;
            const link=event.target.closest?.('a[href]');
            if (!link || !local(link.href)) return;
            event.preventDefault();
            offer(link.href,link.download);
          });
          window.addEventListener('pagehide',()=>files.clear());
          window.addEventListener('pageshow',e=>{ if (e.persisted) bridge.postMessage('ready'); });
          bridge.postMessage('ready');
        })();
        """;
}
