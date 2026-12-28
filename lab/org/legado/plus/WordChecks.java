// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import java.io.*;
import java.util.ArrayList;
import org.json.*;

/** Synthetic inputs only, compiled exclusively into the loopback lab variant. */
final class WordChecks {
    private static JSONObject json(Words.Card c) throws JSONException {
        return new JSONObject().put("term",c.term()).put("book",c.book()).put("example",c.example())
                .put("meaning",c.meaning()).put("mastered",c.mastered()).put("revision",c.revision()).put("hits",c.hits());
    }
    private static Words.Card card(JSONObject o) throws JSONException {
        return new Words.Card(o.getString("term"),o.getString("meaning"),o.getString("book"),o.getString("example"),
                o.getInt("hits"),o.getBoolean("mastered"),o.getLong("revision"));
    }
    static JSONObject run(Context context,JSONObject job) throws Exception {
        Words words=new Words(context);
        JSONObject result=new JSONObject();
        try {
            switch(job.getString("action")) {
                case "reset" -> {
                    for(var d:words.catalog().items()) words.manage(d.id(),"remove");
                    for(;;) {
                        var rows=words.list("",0,0,100).items();
                        if(rows.isEmpty()) break;
                        for(var c:rows) words.remove(c);
                    }
                    words.manual(false);
                }
                case "install" -> {
                    ArrayList<DictionaryImport.Input> inputs=new ArrayList<>();
                    JSONArray names=job.getJSONArray("files");
                    for(int i=0;i<names.length();i++) {
                        String name=names.getString(i);
                        if(!name.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]{1,100}")) throw new IOException("invalid fixture");
                        File file=new File(context.getFilesDir(),"word-inbox/"+name);
                        inputs.add(new DictionaryImport.Input(name,()->new FileInputStream(file)));
                    }
                    var dictionary=new DictionaryImport(inputs);
                    Words.Imported imported;
                    try { imported=words.install(dictionary,null); }
                    catch(Words.Exists exists) {
                        if(!job.optBoolean("overwrite")) throw exists;
                        imported=words.install(dictionary,exists.id);
                    }
                    result.put("name",imported.name()).put("count",imported.count()).put("skipped",imported.skipped());
                }
                case "manual" -> words.manual(job.getBoolean("value"));
                case "manage" -> words.manage(job.getString("key"),job.getString("operation"));
                case "lookup" -> {
                    var c=words.lookup(job.getString("term"),job.optString("following"),job.optString("example"),job.optString("book"));
                    result.put("card",c==null?JSONObject.NULL:json(c));
                }
                case "collect" -> result.put("card",json(words.collect(card(job.getJSONObject("card")))));
                case "master" -> result.put("card",json(words.master(card(job.getJSONObject("card")),job.getBoolean("value"))));
                case "remove" -> words.remove(card(job.getJSONObject("card")));
                case "list","catalog" -> {}
                default -> throw new IOException("invalid action");
            }
        } catch(IOException e) { result.put("error",e.getMessage()).put("exists",e instanceof Words.Exists); }
        var catalog=words.catalog();
        JSONArray items=new JSONArray(),cards=new JSONArray();
        for(var d:catalog.items()) items.put(new JSONObject().put("id",d.id()).put("name",d.name())
                .put("enabled",d.enabled()).put("count",d.count()));
        var batch=words.list(job.optString("query"),job.optInt("filter"),job.optInt("offset"),job.optInt("limit",24));
        for(var c:batch.items()) cards.put(json(c));
        return result.put("items",items).put("manual",catalog.manual()).put("cards",cards).put("total",batch.total());
    }
}
