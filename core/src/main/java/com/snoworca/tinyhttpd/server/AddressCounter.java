package com.snoworca.tinyhttpd.server;

import java.net.InetAddress;
import java.util.HashMap;
import java.util.Map;

/** Counts what each client address holds; addresses holding nothing take no memory. Thread safe. */
final class AddressCounter {

    private final Map<InetAddress, int[]> held = new HashMap<InetAddress, int[]>();

    /** @return false if the address already holds {@code limit} */
    synchronized boolean acquire(InetAddress address, int limit) {
        int[] n = held.get(address);
        if (n == null) {
            held.put(address, new int[] {1});
            return true;
        }
        if (n[0] >= limit) {
            return false;
        }
        n[0]++;
        return true;
    }

    /** @param address the value given to {@link #acquire}: sockets may forget their address once closed */
    synchronized void release(InetAddress address) {
        int[] n = held.get(address);
        if (n != null && --n[0] <= 0) {
            held.remove(address);
        }
    }
}
