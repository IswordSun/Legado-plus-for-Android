// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import org.json.JSONArray;
import org.json.JSONObject;

/** An upload is never replayed to find out whether the first request arrived. */
final class BoxBookTransfer {
    private BoxBookTransfer() {}

    interface Status { void show(int percent,String text); }
    interface Check { void valid() throws IOException; }

    // Keep only the exact identity, never the source URI, book contents or credentials.
    record Key(String device,String url,long size) {
        boolean present(BoxClient client) throws Exception {
            if(!device.equals(client.id)) throw new BoxClient.PairAgain();
            JSONArray items=client.get("shelf").getJSONArray("items");
            for(int i=0;i<items.length();i++) {
                JSONObject item=items.optJSONObject(i);
                if(item==null || !url.equals(item.optString("bookUrl"))) continue;
                if(item.optBoolean("hasLocalFile") && !item.optBoolean("cloudOnly")
                        && item.optLong("fileSize",size)==size) return true;
            }
            return false;
        }
    }

    record Result(String message,Key pending) {
        Result(String message) { this(message,null); }
    }

    static Result check(BoxClient client,Key key) {
        try {
            // A saved address can have changed hands since the POST.
            client.reconnect();
            if(key.present(client)) return new Result("已确认这份原书在 Kindle 书架中");
            return new Result("设备书架中暂未找到这份原书，请稍后核对",key);
        } catch(Exception unavailable) {
            return new Result("未确认导入结果。"+BoxClient.error(unavailable),key);
        }
    }

    static Result send(BoxClient client,InputStream in,long size,String name,String bookUrl,
                       Check check,Status status) throws Exception {
        if(size<=0) throw new BoxClient.Problem("文件为空或大小未知，请先保存到手机");
        Key known=bookUrl==null?null:new Key(client.id,bookUrl,size);
        if(known!=null) {
            status.show(0,"正在核对设备书架…");
            if(known.present(client)) return new Result("已在 Kindle 书架中，无需重传");
        }
        check.valid();
        // A document provider may only support a single read. Hash those bytes in transit.
        MessageDigest hash=known==null?TxtIndex.sha256():null;
        InputStream stream=hash==null?in:new DigestInputStream(in,hash);
        boolean[] uploaded={false};
        JSONObject data;
        try {
            data=client.send(stream,size,name,false,n->{
                uploaded[0]=n==size;
                int pct=(int)(100*n/size);
                status.show(pct,n==size?"已发送，正在等待 Kindle 导入…":"已发送 "+pct+"%");
            });
        } catch(BoxClient.Problem rejected) {
            throw rejected;
        } catch(IOException lost) {
            if(!uploaded[0] || Thread.currentThread().isInterrupted()) throw lost;
            data=null;
        }
        if(data!=null) {
            Result receipt=receipt(data);
            if(receipt!=null) return receipt;
        }
        check.valid();
        status.show(100,"正在核对导入结果…");
        Key key=known!=null?known:new Key(client.id,"local://"+Wire.hex(hash.digest()),size);
        return check(client,key);
    }

    // A batch count may describe a different file that was waiting in the inbox.
    private static Result receipt(JSONObject data) {
        JSONArray items=data.optJSONArray("importItems");
        String name=data.optString("fileName");
        if(items!=null && items.length()>0) {
            for(int i=0;i<items.length();i++) {
                JSONObject item=items.optJSONObject(i);
                if(item==null || name.isEmpty() || !name.equals(item.optString("name"))) continue;
                return switch(item.optString("status")) {
                    case "unchanged" -> new Result("已在 Kindle 书架中");
                    case "added","imported" -> new Result("已导入");
                    case "failed" -> new Result("已送达，Kindle 导入失败");
                    case "pending" -> new Result("已送达，请在 Kindle 上导入");
                    default -> null;
                };
            }
            return null;
        }
        int added=data.optInt("importedCount"), same=data.optInt("unchangedCount"), failed=data.optInt("failedCount");
        if(data.optBoolean("autoImported") && failed==0) {
            if(added==1 && same==0) return new Result("已导入");
            if(added==0 && same==1) return new Result("已在 Kindle 书架中");
        }
        if(!data.optBoolean("autoImported") && added==0 && same==0 && failed==0)
            return new Result("已送达，请在 Kindle 上导入");
        return null;
    }
}
