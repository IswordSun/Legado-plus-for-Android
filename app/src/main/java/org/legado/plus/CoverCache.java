// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.graphics.Bitmap;
import android.util.LruCache;
import java.lang.ref.WeakReference;

/** Retain the same 4 MiB budget. A large grid can still reuse a thumbnail
 * held by the previous visible row when it has just fallen out of the LRU. */
final class CoverCache {
    private final LruCache<String,WeakReference<Bitmap>> recent=new LruCache<>(96);
    private final LruCache<String,Bitmap> memory=new LruCache<String,Bitmap>(4*1024*1024) {
        @Override protected int sizeOf(String key,Bitmap bitmap) { return bitmap.getAllocationByteCount(); }
    };
    synchronized void put(String key,Bitmap bitmap) {
        recent.put(key,new WeakReference<>(bitmap));
        memory.put(key,bitmap);
    }
    synchronized Bitmap get(String key) {
        Bitmap hit=memory.get(key);
        if(hit!=null) return hit;
        WeakReference<Bitmap> ref=recent.get(key);
        return ref==null?null:ref.get();
    }
    synchronized void remove(String key) {
        recent.remove(key);
        memory.remove(key);
    }
}
