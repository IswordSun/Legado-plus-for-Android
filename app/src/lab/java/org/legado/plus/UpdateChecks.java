// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import org.json.JSONArray;
import org.json.JSONObject;

/** Feed contract checks run on the device with the platform's org.json parser. */
final class UpdateChecks {
    private static final String ARCH="arm64-v8a";
    private static final String SHA="0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private static AppUpdate.Release read(JSONObject feed) throws Exception {
        return AppUpdate.parse(feed.toString(),"0.1.9",ARCH);
    }

    private static void reject(JSONObject feed) throws Exception {
        try { read(feed); }
        catch(AppUpdate.Problem expected) { return; }
        throw new IllegalStateException("invalid update accepted");
    }

    static void run() throws Exception {
        JSONObject asset=new JSONObject().put("name","Legado-plus-for-Android-v0.1.10-arm64-v8a.apk")
                .put("size",123456).put("digest","sha256:"+SHA);
        JSONObject feed=new JSONObject().put("tag_name","v0.1.10").put("draft",false)
                .put("prerelease",false).put("assets",new JSONArray().put(asset));
        AppUpdate.Release r=read(feed);
        if(r==null||!r.sha().equals(SHA)||r.size()!=123456||!r.version().equals("0.1.10"))
            throw new IllegalStateException("stable update missed");
        if(read(feed.put("draft",true))!=null || read(feed.put("draft",false).put("prerelease",true))!=null ||
                read(feed.put("prerelease",false).put("tag_name","v0.1.9"))!=null ||
                read(feed.put("tag_name","v0.1.8"))!=null)
            throw new IllegalStateException("non-upgrade offered");
        for(String tag:new String[]{"0.1.10","v0.1.10/other","v0.1.10-rc","v0.1.9999999999999"})
            reject(feed.put("tag_name",tag));
        feed.put("tag_name","v0.1.10");
        for(long size:new long[]{0,-1,128L*1024*1024+1}) {
            asset.put("size",size);
            reject(feed);
        }
        asset.put("size",123456).put("digest","sha256:invalid");
        reject(feed);
        asset.put("digest","sha256:"+SHA).put("name","Legado-plus-for-Android-v0.1.10-x86_64.apk");
        reject(feed);
    }
}
