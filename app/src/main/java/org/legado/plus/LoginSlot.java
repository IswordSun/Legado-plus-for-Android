// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** One detached, data-only login state per slot. No views or callbacks into the old activity. */
final class LoginSlot<T> {
    private static final long TTL=TimeUnit.MINUTES.toMillis(10);
    private final Handler main=new Handler(Looper.getMainLooper());
    private final String key;
    private final Runnable expire=this::clear;
    private String token;
    private long deadline;
    private T value;

    LoginSlot(String key) { this.key=key; }

    void save(Bundle out,T data) {
        clear();
        value=data;
        deadline=SystemClock.elapsedRealtime()+TTL;
        token=UUID.randomUUID().toString();
        out.putString(key,token);
        main.postDelayed(expire,TTL);
    }
    T take(Bundle saved) {
        if(saved==null || token==null || !token.equals(saved.getString(key))) return null;
        T result=SystemClock.elapsedRealtime()<deadline?value:null;
        clear();
        return result;
    }
    T peek() { return value; }
    void clear() {
        main.removeCallbacks(expire);
        token=null;
        value=null;
    }
}
