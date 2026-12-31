// SPDX-License-Identifier: AGPL-3.0-only
// Compile with the Android project's ReadingClock.java on a Java 17+ host.
package org.legado.plus;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

public final class ReadingClockTest {
    private static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    private static final long MIDNIGHT=LocalDate.of(2027,1,1).atStartOfDay(ZONE).toInstant().toEpochMilli();
    private final List<String> saved=new ArrayList<>();
    private final ReadingClock.Sink sink=(day,seconds)->saved.add(day+"+"+seconds);
    private ReadingClock clock=new ReadingClock(0,sink);

    private void sample(long time,boolean foreground,boolean ready) {
        if(clock.sample(foreground,ready,time,MIDNIGHT+time,ZONE)!=(foreground && ready))
            throw new AssertionError("Unexpected timer state at "+time);
    }

    private void check(String... events) {
        if(!saved.equals(List.of(events))) throw new AssertionError("Unexpected writes "+saved);
        saved.clear();
    }

    private void foreground() {
        sample(0,true,false);           // Waiting for the first page.
        sample(2000,true,true);
        sample(2650,true,false);        // Layout or fixed-page decoding.
        sample(5650,true,true);
        sample(6100,false,true);        // Open a dialog.
        check("20270101+1");
        sample(8400,true,true);
        sample(9300,false,true);        // Home / screen off.
        sample(9600,false,false);
        sample(9900,false,true);        // A late result in the background.
        check("20270101+1");
        sample(11200,true,true);
        sample(111200,true,true);       // Suspend without a pause callback.
        sample(114200,false,true);      // Kindle counts gaps of at most 3 s.
        check("20270101+3");
    }

    private void rotate() {
        sample(0,true,true);
        sample(1850,false,true);
        check("20270101+1");
        clock=new ReadingClock(clock.remainder(),sink);
        sample(2000,true,false);
        sample(4000,true,true);
        sample(4150,false,true);
        check("20270101+1");
    }

    private void civilTime() {
        clock.sample(true,true,0,MIDNIGHT-2000,ZONE);
        clock.sample(true,true,3000,MIDNIGHT+1000,ZONE);
        check("20261231+2");
        clock.sample(false,true,3000,MIDNIGHT+1000,ZONE);
        check("20270101+1");
        // A manual wall clock change must never add or subtract elapsed time.
        clock.sample(true,true,5000,MIDNIGHT,ZONE);
        clock.sample(false,true,7000,MIDNIGHT-3600000,ZONE);
        check("20261231+2");
    }

    private void checkpoints() {
        for(int i=0;i<60;i++) sample(1000L*i,true,true);
        check();
        sample(60000,true,true);
        check("20270101+60");
        sample(61000,false,true);
        sample(61100,false,true);
        check("20270101+1");
    }

    public static void main(String[] args) {
        new ReadingClockTest().foreground();
        new ReadingClockTest().rotate();
        new ReadingClockTest().civilTime();
        new ReadingClockTest().checkpoints();
        System.out.println("Reading clock: layout, focus, suspension, rotation, midnight and checkpoints passed");
    }
}
