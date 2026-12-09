package com.gatar.recipedealer.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.Hashtable;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.naming.NameNotFoundException;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.InitialDirContext;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Whether a mail domain accepts mail: it has an MX record (§4: made-up domains give no bounces, a typo shows at
 * once). A DNS failure other than "no such name / no MX" counts as accepting: a resolver hiccup must not block logins.
 * Answers are cached for an hour.
 */
public class DomainCheck {

    private static final Logger log = LoggerFactory.getLogger(DomainCheck.class);
    private static final Duration CACHE = Duration.ofHours(1);

    private record Answer(boolean accepts, Instant at) {
    }

    private final Map<String, Answer> cache = new ConcurrentHashMap<>();

    public boolean acceptsMail(String domain) {
        Answer cached = cache.get(domain);
        if (cached != null && cached.at().plus(CACHE).isAfter(Instant.now())) {
            return cached.accepts();
        }
        boolean accepts = lookup(domain);
        if (cache.size() > 10_000) {
            cache.clear();
        }
        cache.put(domain, new Answer(accepts, Instant.now()));
        return accepts;
    }

    protected boolean lookup(String domain) {
        var env = new Hashtable<String, String>();
        env.put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory");
        env.put("com.sun.jndi.dns.timeout.initial", "2000");
        env.put("com.sun.jndi.dns.timeout.retries", "2");
        try {
            var context = new InitialDirContext(env);
            try {
                Attribute mx = context.getAttributes(domain, new String[] {"MX"}).get("MX");
                return mx != null && mx.size() > 0;
            } finally {
                context.close();
            }
        } catch (NameNotFoundException e) {
            return false;
        } catch (NamingException e) {
            log.warn("MX lookup of {} failed ({}); treating it as accepting mail", domain, e.toString());
            return true;
        }
    }
}
