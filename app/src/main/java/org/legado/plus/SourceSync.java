// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.util.JsonReader;
import android.util.JsonToken;
import java.io.*;
import java.util.*;
import java.util.regex.Pattern;
import org.json.*;
import org.legado.plus.GroupData.Change;

/** Mirror engine/sync.rs merge_rules and engine/sync_edits.rs. A missing rule
 * alone never means deletion. Only a higher explicit revision can restore it. */
final class SourceSync {
    static final String DOMAIN="source_edits_v1";
    private static final Pattern ID=Pattern.compile("[a-f0-9]{64}");
    private final Sources local;
    private final Dav dav;
    private Map<String,Change<Boolean>> edits;
    private Map<String,SourceRule> result;
    private int conflicts;
    SourceSync(Context c,DavAccount a,Dav dav) throws Exception {
        this.dav=dav;
        local=Sources.snapshot(c,a.id);
        edits=dav.sourceEdits(local.edits);
    }
    static JSONObject ledger(Map<String,Change<Boolean>> rows) throws JSONException {
        return ShelfDocument.rows(rows);
    }
    static Map<String,Change<Boolean>> changes(String text) throws JSONException {
        Map<String,Change<Boolean>> rows=new TreeMap<>();
        try(JsonReader in=new JsonReader(new StringReader(text))) {
            in.beginObject();
            while(in.hasNext()) {
                String id=in.nextName();
                Change<Boolean> row=ShelfDocument.change(in,Boolean.class);
                if(!ID.matcher(id).matches() || row.revision==Long.MAX_VALUE || rows.put(id,row)!=null)
                    throw new JSONException("invalid source edit");
            }
            in.endObject();
            if(in.peek()!=JsonToken.END_DOCUMENT) throw new JSONException("extra edits");
        } catch(IOException|IllegalStateException|NumberFormatException bad) {
            throw new JSONException("invalid source edits");
        }
        return rows;
    }
    static boolean mergeEdits(Map<String,Change<Boolean>> cloud,Map<String,Change<Boolean>> local) {
        boolean changed=false;
        for(Map.Entry<String,Change<Boolean>> e:local.entrySet()) {
            Change<Boolean> old=cloud.get(e.getKey());
            if(e.getValue().wins(old)) changed=true;
            else if(old.wins(e.getValue())) continue;
            cloud.put(e.getKey(),e.getValue());
        }
        return changed;
    }
    private boolean removed(String key) {
        Change<Boolean> change=edits.get(key);
        return change!=null && change.value;
    }

    // Rebuild from the latest GET on every 412. The local baseline remains
    // unchanged until the complete shared document is committed or read back.
    Dav.Body merge(Map<String,SourceRule> cloud) throws Exception {
        conflicts=0;
        // A concurrent deletion or restore can change both documents. Re-read
        // the edit ledger after a failed PUT and on contradictory membership.
        boolean recheck=result!=null;
        if(!recheck) for(SourceRule row:cloud.values()) if(removed(row.key)) { recheck=true; break; }
        if(!recheck) for(SourceRule row:local.rules.values())
            if(local.baseline.containsKey(row.key) && !cloud.containsKey(row.item.url)) { recheck=true; break; }
        if(recheck) edits=dav.sourceEdits(edits);
        boolean changed=cloud.values().removeIf(rule->removed(rule.key));
        for(SourceRule here:local.rules.values()) {
            if(removed(here.key)) continue;
            String url=here.item.url;
            SourceRule there=cloud.get(url);
            if(there==null) {
                cloud.put(url,here);
                changed=true;
                continue;
            }
            String previous=local.baseline.get(here.key);
            boolean update=false;
            if(!here.version.equals(there.version) && (previous==null || !previous.startsWith(here.version))) {
                if(previous!=null && previous.startsWith(there.version)) update=true;
                else conflicts++;
            }
            boolean enabled=there.item.enabled;
            if(previous!=null && here.item.enabled!=previous.endsWith("1")) enabled=here.item.enabled;
            if(update) {
                cloud.put(url,here.change("kindleSourceFile",there.file.isEmpty()?here.binding():there.file,
                        "enabled",String.valueOf(enabled)));
                changed=true;
            } else if(enabled!=there.item.enabled) {
                cloud.put(url,there.change("enabled",String.valueOf(enabled)));
                changed=true;
            }
        }
        result=cloud;
        return changed?SourceRule.body(cloud):null;
    }

    int finish(Context c) throws Exception {
        Sources.accept(c,local,result,edits);
        return conflicts;
    }
}
