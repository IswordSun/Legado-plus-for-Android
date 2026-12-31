// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

/** Main-thread accounting for one open book. Only the sink schedules disk work. */
final class ReadingClock {
    interface Sink { void record(int day,long seconds); }
    private final Sink sink;
    private long last=-1;
    private int fraction, day, pending;

    ReadingClock(int remainder,Sink sink) {
        this.sink=sink;
        fraction=remainder>=0 && remainder<1000 ? remainder : 0;
    }

    int remainder() { return fraction; }

    // Like Kindle's reading_tick, ignore gaps longer than three seconds. Never
    // measure durations with wall time; use it only to assign completed seconds.
    boolean sample(boolean foreground,boolean ready,long elapsed,long wall,ZoneId zone) {
        long delta=elapsed-last;
        if(last>=0 && delta>0 && delta<=3000) {
            fraction+=(int)delta;
            while(fraction>=1000) {
                fraction-=1000;
                // A second ending exactly at midnight belongs to yesterday.
                LocalDate date=Instant.ofEpochMilli(wall-fraction-1).atZone(zone).toLocalDate();
                int key=date.getYear()*10000+date.getMonthValue()*100+date.getDayOfMonth();
                if(key!=day) {
                    flush();
                    day=key;
                }
                if(++pending>=60) flush();
            }
        }
        last=foreground && ready ? elapsed : -1;
        if(!foreground) flush();
        return last>=0;
    }

    private void flush() {
        if(pending>0) sink.record(day,pending);
        pending=0;
    }
}
