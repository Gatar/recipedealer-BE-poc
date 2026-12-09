package com.gatar.recipedealer.auth;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Counts events per key within a sliding window ("the last 24 h", §14), in memory (reset on restart: accepted, §4).
 * Random keys must not grow the map without bound: past {@code maxKeys} it is cleared, which only resets budgets.
 */
public class SlidingWindows {

    private final Duration window;
    private final int maxKeys;
    private final Clock clock;
    private final Map<String, Deque<Instant>> events = new ConcurrentHashMap<>();

    public SlidingWindows(Duration window, int maxKeys, Clock clock) {
        this.window = window;
        this.maxKeys = maxKeys;
        this.clock = clock;
    }

    /** Events of the key within the window. */
    public int count(String key) {
        Deque<Instant> deque = events.get(key);
        if (deque == null) {
            return 0;
        }
        synchronized (deque) {
            prune(deque);
            return deque.size();
        }
    }

    public void add(String key) {
        if (events.size() >= maxKeys) {
            events.clear();
        }
        Deque<Instant> deque = events.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (deque) {
            prune(deque);
            deque.addLast(clock.instant());
        }
    }

    /** Adds an event unless the key already has {@code limit} within the window; false when it had. */
    public boolean tryAdd(String key, int limit) {
        if (events.size() >= maxKeys) {
            events.clear();
        }
        Deque<Instant> deque = events.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (deque) {
            prune(deque);
            if (deque.size() >= limit) {
                return false;
            }
            deque.addLast(clock.instant());
            return true;
        }
    }

    public void reset() {
        events.clear();
    }

    private void prune(Deque<Instant> deque) {
        Instant oldest = clock.instant().minus(window);
        while (!deque.isEmpty() && !deque.peekFirst().isAfter(oldest)) {
            deque.removeFirst();
        }
    }

    /** The network of a client address for collective limits: IPv4 /24, IPv6 /48; null stays null. */
    public static String wideNetwork(String address) {
        if (address == null) {
            return null;
        }
        String host = address.endsWith("/64") ? address.substring(0, address.length() - 3) : address;
        try {
            byte[] bytes = InetAddress.getByName(host).getAddress();
            int keep = bytes.length == 4 ? 3 : 6;
            for (int i = keep; i < bytes.length; i++) {
                bytes[i] = 0;
            }
            return InetAddress.getByAddress(bytes).getHostAddress() + (bytes.length == 4 ? "/24" : "/48");
        } catch (UnknownHostException e) {
            return address;
        }
    }
}
