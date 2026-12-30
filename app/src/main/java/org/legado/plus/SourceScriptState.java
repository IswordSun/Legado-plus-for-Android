// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.util.*;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Regular scripts run in a fresh reader process per page. Carry just the
 * source's own variables and caches across calls, never its login profile.
 * No locks are held over the network. A logout invalidates in-flight writes. */
final class SourceScriptState {
    private static final int SLOTS=24;
    private static final int MAX_CHARS=4*1024*1024;
    private static final String PURPOSE="source-variables-v1:";
    private static final class Slot {
        String vars="", disk="", memory="";
        boolean loaded;
        long revision;
    }
    private static final Map<String,Slot> slots=new LinkedHashMap<>(32,.75f,true);
    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("reader-source-variables-v1",Context.MODE_PRIVATE);
    }
    // A random per-installation seed gives scripts a stable pseudonym
    // per DAV owner and rule version, never an Android hardware ID.
    static synchronized String device(Context c,String key) {
        SharedPreferences p=c.getSharedPreferences("reader-source-device-v1",Context.MODE_PRIVATE);
        String seed=p.getString("seed",null);
        if(seed==null) {
            seed=UUID.randomUUID().toString();
            p.edit().putString("seed",seed).apply();
        }
        return Wire.digest(seed+"\n"+key).substring(0,16);
    }
    static String device(Context c,String owner,SourceRule rule) {
        return device(c,owner+"."+rule.version);
    }
    private static synchronized Slot slot(String key) {
        Slot slot=slots.computeIfAbsent(key,ignored->new Slot());
        if(slots.size()>SLOTS) slots.remove(slots.keySet().iterator().next());
        return slot;
    }
    static synchronized void clear(Context c,String key) {
        slots.remove(key);
        prefs(c).edit().remove(key).apply();
    }
    static synchronized void prune(Context c,String owner,Set<String> live) {
        String prefix=owner+".";
        slots.keySet().removeIf(k->k.startsWith(prefix) && !live.contains(k));
        SharedPreferences p=prefs(c);
        SharedPreferences.Editor edit=p.edit();
        for(String k:p.getAll().keySet()) if(k.startsWith(prefix) && !live.contains(k)) edit.remove(k);
        edit.apply();
    }

    private static void load(Context c,String key,Slot slot) {
        if(slot.loaded) return;
        slot.loaded=true;
        String text=prefs(c).getString(key,null);
        if(text==null) return;
        try {
            String sealed=text.substring(text.indexOf(':')+1);
            byte[] doc=SourceCipher.open(PURPOSE+key,sealed);
            JSONArray data=new JSONArray(new String(doc,UTF_8));
            String vars=data.getString(0), disk=data.getString(1);
            slot.vars=vars;
            slot.disk=disk;
        } catch(Exception unavailable) {
            // A missing device key or stale cache must not prevent reading.
        }
    }

    private static long age(String value) {
        try { return Long.parseLong(value.substring(0,value.indexOf(':'))); }
        catch(RuntimeException invalid) { return 0; }
    }
    private static void save(Context c,String key,String sealed) {
        SharedPreferences prefs=prefs(c);
        Map<String,?> stored=prefs.getAll();
        ArrayList<String> keys=new ArrayList<>(stored.keySet());
        keys.remove(key);
        keys.sort(Comparator.comparingLong(k->age((String)stored.get(k))));
        SharedPreferences.Editor edit=prefs.edit();
        int total=sealed.length();
        for(String k:keys) total+=((String)stored.get(k)).length();
        for(int i=0;i<keys.size() && (keys.size()-i>=SLOTS || total>MAX_CHARS);i++) {
            String k=keys.get(i);
            total-=((String)stored.get(k)).length();
            edit.remove(k);
        }
        edit.putString(key,sealed).apply();
    }

    static JSONObject parse(Context c,String owner,SourceRule rule,String stage,String raw,
            String url,String body,String next) throws IOException {
        OnlineRequest.Transfer transfer=OnlineRequest.background.get();
        boolean callbacks=url.startsWith("data:") || raw.contains("jsLib") || raw.contains("java")
                || raw.contains("ajax");
        if(transfer!=null && transfer.linkPreview || !callbacks &&
                !(raw.contains("Variable") || raw.contains("cache") || raw.contains("androidId")
                || raw.contains("deviceID") || raw.contains("source.")))
            return OnlineParser.parse(c,stage,raw,url,body,next);

        // Dynamic headers are recomputed for each subrequest. They may use
        // a library but cannot recursively issue another subrequest.
        boolean pages=callbacks && (!"request".equals(stage) || body.contains("\"search\":true"));
        ScriptHost host=callbacks ? new ScriptHost(c,owner,rule,pages) : null;
        String key=owner+"."+rule.version;
        Slot slot=slot(key);
        String snapshot;
        long revision;
        synchronized(slot) {
            OnlineRequest.check();
            if(!owner.equals(DavAccount.get(c).id)) throw new Online.Problem("账号已更改，请重新搜索");
            load(c,key,slot);
            revision=slot.revision;
            snapshot=new JSONArray().put(slot.vars).put(slot.disk).put(slot.memory).put(device(c,key)).toString();
        }
        JSONObject result=OnlineParser.parse(c,stage,raw,url,body,next,snapshot,host);
        Object change=result.remove("__scriptState");
        OnlineRequest.check();
        if(host!=null) host.check();
        else if(!SourceSessions.current(c,owner,rule.item.url,rule.version))
            throw new Online.Problem("书源或账号已更新，请重新搜索");
        synchronized(slot) {
            if(slot.revision!=revision && change instanceof JSONArray)
                throw new Online.Problem("书源变量已更新，请重试");
            try {
                String vars=slot.vars, disk=slot.disk, memory=slot.memory, sealed=null;
                if(change instanceof JSONArray data) {
                    vars=data.getString(0);
                    disk=data.getString(1);
                    memory=data.getString(2);
                    if(!vars.equals(slot.vars) || !disk.equals(slot.disk)) {
                        byte[] bytes=new JSONArray().put(vars).put(disk).toString().getBytes(UTF_8);
                        sealed=System.currentTimeMillis()+":"+SourceCipher.seal(PURPOSE+key,bytes);
                    }
                }
                synchronized(SourceScriptState.class) {
                    if(slots.get(key)!=slot) throw new Online.Problem("书源状态已变化，请重试");
                    if(sealed!=null) save(c,key,sealed);
                    if(sealed!=null || !memory.equals(slot.memory)) slot.revision++;
                    slot.vars=vars;
                    slot.disk=disk;
                    slot.memory=memory;
                }
            } catch(Online.Problem stale) { throw stale; }
            catch(Exception invalid) { throw new Online.Problem("无法安全保存本机书源变量"); }
            return result;
        }
    }
}
