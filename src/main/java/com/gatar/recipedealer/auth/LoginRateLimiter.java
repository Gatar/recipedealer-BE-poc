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
 * Limits failed password, registration-code, invitation-code and login-code attempts, without a global lock (stage 2
 * of docs/accounts-simplification.md: one attacker must not block everyone):
 * <ul>
 * <li>5 per key within 15 minutes. A key naming one account ({@code user:<name>}) is counted across all addresses;
 * a shared key (registration, invitation, login code) is counted per client address, since its codes are random
 * and too many to guess;</li>
 * <li>20 per client address within an hour, all keys together (IPv6: per /64).</li>
 * </ul>
 * While a limit is exhausted, attempts answer 429 without checking the password. The client address comes from
 * Caddy's {@code X-Forwarded-For} ({@code server.forward-headers-strategy}); no address (tests outside a request):
 * only the per-key limit applies; a loopback address (local calls, MockMvc tests) has no per-address budget. In
 * memory, reset on restart.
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
        return address != null && !address.equals("127.0.0.1") && !address.equals("0:0:0:0:0:0:0:0/64");
    }

    private static String scoped(String key, String address) {
        return key.startsWith("user:") || address == null ? key : key + "@" + address;
    }

    /** The client address of the current request; IPv6 cut to its /64 network. Null outside a request. */
    static String clientAddress() {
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
