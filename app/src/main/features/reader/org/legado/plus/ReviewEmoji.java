// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.os.SystemClock;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ImageSpan;
import android.util.LruCache;
import android.widget.TextView;
import java.io.IOException;
import java.util.*;
import java.util.regex.*;
import org.json.*;

/** Optional artwork for one visible page of public Jinjiang comments. */
final class ReviewEmoji {
    private static final String SITE="https://www.jjwxc.net";
    private static final Pattern IMAGE=Pattern.compile("https://i9-static\\.jjwxc\\.net/tmp/emoji/[a-zA-Z0-9_-]{1,59}\\.png");
    private static final Pattern TAG=Pattern.compile("\\[([^\\[\\]\\r\\n]{1,20})\\]");
    private static final LruCache<String,Bitmap> images=new LruCache<String,Bitmap>(1024*1024) {
        @Override protected int sizeOf(String key,Bitmap value) {return value.getAllocationByteCount();}
    };
    private static final LruCache<String,Long> failures=new LruCache<>(128);
    private static volatile Map<String,String> catalog=Collections.emptyMap();
    private static long refresh;
    private final Set<String> wanted=new LinkedHashSet<>();
    private final List<TextView> labels=new ArrayList<>();

    static boolean valid(String url) { return IMAGE.matcher(url).matches(); }

    private static synchronized void update(Context c) throws IOException,JSONException {
        long now=SystemClock.elapsedRealtime();
        if(now<refresh) return;
        JSONObject plan=new JSONObject().put("url",SITE+"/app.jjwxc/Pc/Emoji/getList").put("referer",SITE);
        JSONObject response=new JSONObject(OnlineRequest.review(c,plan).body);
        if(response.optInt("code")!=200) return;
        JSONArray groups=response.getJSONArray("data");
        Map<String,String> entries=new HashMap<>();
        for(int i=0;i<groups.length() && entries.size()<4096;i++) {
            JSONObject group=groups.optJSONObject(i);
            JSONArray list=group==null?null:group.optJSONArray("emoji_list");
            if(list==null) continue;
            for(int j=0;j<list.length() && entries.size()<4096;j++) {
                JSONObject item=list.optJSONObject(j);
                if(item==null) continue;
                String name=item.optString("emoji_name",""),url=item.optString("emoji_url","");
                if(!name.isEmpty() && name.length()<=40 && valid(url)) entries.put(name,url);
            }
        }
        catalog=entries;
        refresh=now+86400000L;
    }

    private static Bitmap decode(byte[] data) {
        BitmapFactory.Options opts=new BitmapFactory.Options();
        opts.inJustDecodeBounds=true;
        BitmapFactory.decodeByteArray(data,0,data.length,opts);
        if(!"image/png".equals(opts.outMimeType) || opts.outWidth<1 || opts.outWidth>128
                || opts.outHeight<1 || opts.outHeight>128) return null;
        return BitmapFactory.decodeByteArray(data,0,data.length);
    }

    // On the UI thread. Keep original text for accessibility and failed images.
    void bind(TextView label) {
        if(draw(label,true)) labels.add(label);
    }

    private boolean draw(TextView label,boolean collect) {
        String text=label.getText().toString();
        Matcher tags=TAG.matcher(text);
        SpannableString spans=null;
        boolean pending=false;
        for(int count=0;count<64 && tags.find();count++) {
            String name=tags.group(1),url=catalog.get(name);
            Bitmap image=url==null?null:images.get(url);
            if(image==null) {
                if(collect && wanted.size()<24) { wanted.add(name);pending=true; }
                continue;
            }
            if(spans==null) spans=new SpannableString(text);
            int size=Math.round(label.getTextSize());
            BitmapDrawable icon=new BitmapDrawable(label.getResources(),image);
            icon.setBounds(0,0,size,size);
            spans.setSpan(new ImageSpan(icon,ImageSpan.ALIGN_BASELINE),tags.start(),tags.end(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if(spans!=null) label.setText(spans);
        return pending;
    }

    boolean pending() {return !wanted.isEmpty();}
    void display() {for(TextView label:labels) draw(label,false);}

    // A single bounded background batch per visible page, using the panel's cancellation guard.
    boolean load(Context c) {
        try { update(c); }
        catch(IOException | JSONException ignored) { return false; }
        boolean loaded=false;
        long end=SystemClock.elapsedRealtime()+6000;
        for(String name:wanted) {
            if(Thread.currentThread().isInterrupted() || SystemClock.elapsedRealtime()>end) break;
            String url=catalog.get(name);
            if(url==null) continue;
            if(images.get(url)!=null) { loaded=true;continue; }
            Long retry=failures.get(url);
            if(retry!=null && retry>SystemClock.elapsedRealtime()) continue;
            try {
                Bitmap image=decode(OnlineRequest.reviewIcon(c,url));
                if(image!=null) {images.put(url,image);loaded=true;continue;}
            } catch(IOException ignored) {
                if(Thread.currentThread().isInterrupted()) break;
            }
            failures.put(url,SystemClock.elapsedRealtime()+60000);
        }
        return loaded;
    }
}
