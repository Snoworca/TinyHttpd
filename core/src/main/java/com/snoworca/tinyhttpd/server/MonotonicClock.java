package com.snoworca.tinyhttpd.server;

/** Milliseconds for timeouts: unlike the wall clock it never jumps, so setting the time drops no connections. */
final class MonotonicClock {

    private static final long START = System.nanoTime();

    /** Keeps every value far above 0, which marks an unset time, and any time "long ago" representable. */
    private static final long OFFSET = 1L << 40;

    private MonotonicClock() {
    }

    static long millis() {
        return OFFSET + (System.nanoTime() - START) / 1000000;
    }
}
