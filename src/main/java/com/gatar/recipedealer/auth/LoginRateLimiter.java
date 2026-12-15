package com.gatar.recipedealer.auth;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.gatar.recipedealer.web.ApiException;

import io.github.bucket4j.Bucket;

/**
 * Limits failed attempts with codes and secrets (e-mail codes, pairing codes, restore secrets), without a global lock
 * (one attacker must not block everyone, docs/accounts-simplification.md §4):
 * <ul>
 * <li>5 per key and client address within 15 minutes (keys: {@code email_code}, {@code pairing},
 * {@code restore});</li>
 * <li>20 per client address within an hour, all keys together (IPv6: per /64).</li>
 * </ul>
 * While a limit is exhausted, attempts answer 429 without checking. The client address comes from Caddy's
 * {@code X-Forwarded-For} ({@code server.forward-headers-strategy}); no address (tests outside a request): only the
 * per-key limit applies; a loopback address (local calls, MockMvc tests) has no per-address budget. In memory, reset
 * on restart.
 */
@Component
public class LoginRateLimiter {

    static final int MAX_FAILURES_PER_KEY = 5;
    static final int MAX_FAILURES_PER_ADDRESS = 20;
    /** Random names and addresses must not grow the maps without bound; forgetting all only resets their budgets. */
    private static final int MAX_KEYS = 10_000;

    private final Map<String, Bucket> perKey = new ConcurrentHashMap<>();
    private final Map<String, Bucket> perAddress = new ConcurrentHashMap<>();

    private static Bucket keyBucket() {
        return Bucket.builder()
                .addLimit(limit -> limit.capacity(MAX_FAILURES_PER_KEY).refillGreedy(MAX_FAILURES_PER_KEY, Duration.ofMinutes(15)))
                .build();
    }

    private static Bucket addressBucket() {
        return Bucket.builder()
                .addLimit(limit -> limit.capacity(MAX_FAILURES_PER_ADDRESS)
                        .refillGreedy(MAX_FAILURES_PER_ADDRESS, Duration.ofHours(1)))
                .build();
    }

    /** Throws 429 while the key's or the client address's budget is exhausted. */
    public void check(String key) {
        String address = clientAddress();
        if (exhausted(perKey.get(scoped(key, address))) || (limited(address) && exhausted(perAddress.get(address)))) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "too_many_requests",
                    "too many failed attempts, try again later");
        }
    }

    /** Records a failed attempt for the key and the client address. */
    public void failure(String key) {
        String address = clientAddress();
        if (perKey.size() >= MAX_KEYS) {
            perKey.clear();
        }
        perKey.computeIfAbsent(scoped(key, address), k -> keyBucket()).tryConsume(1);
        if (limited(address)) {
            if (perAddress.size() >= MAX_KEYS) {
                perAddress.clear();
            }
            perAddress.computeIfAbsent(address, k -> addressBucket()).tryConsume(1);
        }
    }

    /** For tests. */
    public void reset() {
        perKey.clear();
        perAddress.clear();
    }

    private static boolean exhausted(Bucket bucket) {
        return bucket != null && bucket.getAvailableTokens() <= 0;
    }

    private static boolean limited(String address) {
        return address != null && !loopback(address);
    }

    /** Local calls and MockMvc tests: not limited per address. */
    static boolean loopback(String address) {
        return address.equals("127.0.0.1") || address.equals("0:0:0:0:0:0:0:0/64");
    }

    private static String scoped(String key, String address) {
        return address == null ? key : key + "@" + address;
    }

    /** The client address of the current request; IPv6 cut to its /64 network. Null outside a request. */
    public static String clientAddress() {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) {
            return null;
        }
        return network(attributes.getRequest().getRemoteAddr());
    }

    static String network(String address) {
        if (address == null || address.isBlank()) {
            return null;
        }
        try {
            byte[] bytes = InetAddress.getByName(address.strip()).getAddress();
            if (bytes.length == 16) {
                for (int i = 8; i < 16; i++) {
                    bytes[i] = 0;
                }
                return InetAddress.getByAddress(bytes).getHostAddress() + "/64";
            }
            return InetAddress.getByAddress(bytes).getHostAddress();
        } catch (UnknownHostException e) {
            return address;
        }
    }
}
