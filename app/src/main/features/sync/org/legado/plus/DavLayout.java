// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.util.*;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** One case-sensitive WebDAV namespace, shared with engine/dav_v2.rs. */
final class DavLayout {
    static final String ROOT="LegadoPlus/", SYNC=ROOT+"Sync/", BOOKS=ROOT+"Books/", COVERS=ROOT+"Covers/",
            FONTS=ROOT+"Fonts/", DICTIONARIES=ROOT+"Dictionaries/", SOURCES=ROOT+"Sources/";
    static final String LIBRARY=SYNC+"library.json", PROGRESS=SYNC+"progress.json", GROUPS=SYNC+"groups.json",
            RULES=SOURCES+"rules.json", RESOURCES=SYNC+"resources.json";
    static String path(String domain) {
        return switch(domain) {
            case "shelf_order_v1" -> SYNC+"order.json";
            case "shelf_editions_v1" -> SYNC+"editions.json";
            case "shelf_edits_v1" -> SYNC+"changes.json";
            case "annotations_v1" -> SYNC+"annotations.json";
            case "reading_stats_v1" -> SYNC+"statistics.json";
            case "source_edits_v1" -> SOURCES+"changes.json";
            case "shelf_covers_v1" -> COVERS+"index.json";
            case "cover_edits_v1" -> COVERS+"changes.json";
            case "reading_fonts_v1" -> FONTS+"index.json";
            case "reading_dictionaries_v1" -> DICTIONARIES+"index.json";
            default -> throw new IllegalArgumentException("Unknown sync domain");
        };
    }
    static String resource(ResourceSync.Item item) {
        return (item.kind()==ResourceSync.Kind.FONT?FONTS:DICTIONARIES)+item.filename();
    }

    static JSONObject document(JSONObject rows) throws JSONException {
        return new JSONObject().put("version",2).put("books",rows);
    }
    static JSONObject rows(JSONObject doc) throws JSONException {
        if(doc.length()!=2 || !Integer.valueOf(2).equals(doc.get("version"))) throw new JSONException("version");
        return doc.getJSONObject("books");
    }

    private static JSONObject metadata(JSONObject row) throws JSONException {
        return new JSONObject().put("binding",row.getJSONObject("binding"))
                .put("name",row.getString("name")).put("author",row.getString("author"));
    }
    private record Parts(String library,String progress) {}
    private static Parts parts(JSONObject all) throws JSONException {
        JSONObject books=new JSONObject(), positions=new JSONObject();
        JSONObject records=CloudShelf.records(all);
        for(Iterator<String> keys=records.keys(); keys.hasNext();) {
            String id=keys.next();
            JSONObject row=records.getJSONObject(id), pos=row.getJSONObject("positions");
            books.put(id,metadata(row));
            if(pos.length()>0) positions.put(id,pos);
        }
        return new Parts(document(books).toString(),document(positions).toString());
    }

    private final Dav dav;
    DavLayout(Dav dav) { this.dav=dav; }

    // Reading progress first and publishing book identities first guarantees
    // that every anchor belongs to an existing record, even across a 412.
    JSONObject library(Dav.Merge merge) throws Exception {
        for(int attempt=0;attempt<4;attempt++) {
            boolean writing=merge!=null;
            Dav.Snapshot progress=dav.get(PROGRESS,writing,true), catalog=dav.get(LIBRARY,writing,true);
            if(catalog==null && progress!=null) throw new JSONException("Missing V2 library");
            JSONObject old=null;
            if(progress==null) {
                Dav.Snapshot v1=dav.get(Dav.ROOT+"library_v1.json",writing,true);
                if(v1!=null) {
                    old=(JSONObject)Dav.parse(v1.text);
                    JSONObject records=CloudShelf.records(old);
                    if(writing) dav.books.enqueue(records);
                }
            }
            JSONObject all;
            if(catalog==null) {
                if(!writing && old==null) return null;
                all=old==null?new JSONObject(CloudShelf.EMPTY):old;
            } else {
                JSONObject books=rows((JSONObject)Dav.parse(catalog.text));
                JSONObject anchors=progress!=null?rows((JSONObject)Dav.parse(progress.text)):
                        old==null?new JSONObject():rows(new JSONObject(parts(old).progress()));
                for(Iterator<String> keys=books.keys(); keys.hasNext();) {
                    String id=keys.next();
                    JSONObject row=books.getJSONObject(id);
                    if(row.has("positions")) throw new JSONException("ambiguous positions");
                    JSONObject pos=anchors.has(id)?anchors.getJSONObject(id):new JSONObject();
                    anchors.remove(id);
                    row.put("positions",pos);
                }
                if(anchors.length()!=0) throw new JSONException("Unbound progress");
                all=new JSONObject().put("version",1).put("books",books);
            }
            if(!writing) { CloudShelf.records(all); return all; }
            Parts before=parts(all);
            int previousCount=all.getJSONObject("books").length();
            boolean changed=merge.apply(all);
            boolean removing=all.getJSONObject("books").length()<previousCount;
            if(!changed && old==null && (catalog==null || progress!=null)) return all;
            Parts after=parts(all);
            byte[] meta=after.library().getBytes(UTF_8), pos=after.progress().getBytes(UTF_8);
            if(Math.max(meta.length,pos.length)>Dav.LIMIT) throw new Dav.Problem("书架或进度超过 4 MiB，已保留原文件");
            // Deletion is a separate pass. Remove anchors first so interruption
            // leaves an empty book, never a progress row without a binding.
            boolean writeProgress=progress==null || !after.progress().equals(before.progress());
            if(removing && writeProgress &&
                    !dav.put(PROGRESS,progress==null?null:progress.tag,new Dav.Body(pos),null)) continue;
            if((catalog==null || !after.library().equals(before.library())) &&
                    !dav.put(LIBRARY,catalog==null?null:catalog.tag,new Dav.Body(meta),null)) continue;
            if(!removing && writeProgress &&
                    !dav.put(PROGRESS,progress==null?null:progress.tag,new Dav.Body(pos),null)) continue;
            return all;
        }
        throw new Dav.Problem("其他设备正在同步书架，请稍后再试");
    }

    GroupData organization(GroupData local,SourceSync sources) throws Exception {
        for(int attempt=0;attempt<4;attempt++) {
            // Android can opt in to either domain independently. In particular
            // a group-only sync must not transfer or republish source rules.
            Dav.Snapshot groups=local==null?null:dav.get(GROUPS,true,true);
            Dav.Snapshot rules=sources==null?null:dav.get(RULES,true,true);
            boolean missingGroups=local!=null && groups==null, missingRules=sources!=null && rules==null;
            Dav.Snapshot legacy=missingGroups || missingRules?dav.get(Dav.ROOT+ShelfDocument.DOMAIN+".json",true,true):null;
            ShelfDocument fallback=legacy==null?ShelfDocument.parse(ShelfDocument.EMPTY,false):legacy.shelf;
            GroupData current=groups==null?fallback.data:ShelfDocument.group(groups.text);
            ShelfDocument source=rules==null?fallback:rules.shelf;
            boolean changed=local!=null && current.merge(local,true);
            Dav.Body updated=source.mergeRules(sources);
            if(!changed && updated==null && legacy==null) return current;
            try {
                if((missingGroups || changed) && !dav.put(GROUPS,groups==null?null:groups.tag,
                        new Dav.Body(ShelfDocument.encode(current).getBytes(UTF_8)),null)) continue;
                if((missingRules || updated!=null) && !dav.put(RULES,rules==null?null:rules.tag,
                        updated==null?source.originalRules():updated,null)) continue;
                return current;
            } catch(java.io.IOException lost) {
                if(attempt==3 || !Dav.interrupted("PUT shelf groups",lost)) throw lost;
            }
        }
        throw new Dav.Problem("其他设备正在同步分组或书源，请稍后再试");
    }
}
