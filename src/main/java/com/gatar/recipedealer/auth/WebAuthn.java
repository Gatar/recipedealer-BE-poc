package com.gatar.recipedealer.auth;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The few parts of WebAuthn a restore key (Credential Manager "Restore Credentials") needs: base64url, the client
 * data, the authenticator data, the COSE key of a registration (read with a minimal CBOR decoder: maps, arrays,
 * integers, byte and text strings, simple values; no tags, no indefinite lengths) and the ES256 signature.
 */
final class WebAuthn {

    /** SubjectPublicKeyInfo of an EC P-256 key up to the 65-byte uncompressed point. */
    private static final byte[] P256_SPKI_PREFIX =
            HexFormat.of().parseHex("3059301306072a8648ce3d020106082a8648ce3d030107034200");

    private WebAuthn() {
    }

    static byte[] decode(String base64url) {
        if (base64url == null) {
            throw new IllegalArgumentException("missing value");
        }
        return Base64.getUrlDecoder().decode(base64url.strip().replace('+', '-').replace('/', '_'));
    }

    static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] sha256(String text) {
        return sha256(text.getBytes(StandardCharsets.UTF_8));
    }

    /** {@code flags}: bit 0 user present, bit 6 attested credential data. */
    record AuthData(byte[] rpIdHash, int flags, byte[] credentialId, byte[] publicKeySpki) {
    }

    static AuthData authData(byte[] data) {
        if (data.length < 37) {
            throw new IllegalArgumentException("authenticator data too short");
        }
        byte[] rpIdHash = Arrays.copyOfRange(data, 0, 32);
        int flags = data[32] & 0xff;
        if ((flags & 0x40) == 0) {
            return new AuthData(rpIdHash, flags, null, null);
        }
        if (data.length < 55) {
            throw new IllegalArgumentException("attested credential data too short");
        }
        int length = ((data[53] & 0xff) << 8) | (data[54] & 0xff);
        if (55 + length > data.length) {
            throw new IllegalArgumentException("credential id too long");
        }
        byte[] credentialId = Arrays.copyOfRange(data, 55, 55 + length);
        Object cose = new Cbor(data, 55 + length).read();
        return new AuthData(rpIdHash, flags, credentialId, spki(cose));
    }

    /** {@code authData} of a CBOR attestation object (format "none" or any other: the statement is not checked). */
    static byte[] attestationAuthData(byte[] attestationObject) {
        if (new Cbor(attestationObject, 0).read() instanceof Map<?, ?> map && map.get("authData") instanceof byte[] a) {
            return a;
        }
        throw new IllegalArgumentException("attestation object without authData");
    }

    /** A COSE EC2 P-256 ES256 key → X.509 SubjectPublicKeyInfo. */
    static byte[] spki(Object cose) {
        if (!(cose instanceof Map<?, ?> key)) {
            throw new IllegalArgumentException("COSE key is not a map");
        }
        if (!Long.valueOf(2).equals(key.get(1L)) || !Long.valueOf(-7).equals(key.get(3L))
                || !Long.valueOf(1).equals(key.get(-1L))
                || !(key.get(-2L) instanceof byte[] x) || !(key.get(-3L) instanceof byte[] y)
                || x.length != 32 || y.length != 32) {
            throw new IllegalArgumentException("not an ES256 P-256 key");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(P256_SPKI_PREFIX);
        out.write(4);
        out.writeBytes(x);
        out.writeBytes(y);
        return out.toByteArray();
    }

    /** The key, refused unless it is EC P-256. */
    static PublicKey p256(byte[] spki) {
        try {
            PublicKey key = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(spki));
            if (!(key instanceof ECPublicKey ec) || ec.getParams().getCurve().getField().getFieldSize() != 256
                    || !ec.getParams().getOrder().equals(new BigInteger(
                    "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551", 16))) {
                throw new IllegalArgumentException("not a P-256 key");
            }
            return key;
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("not a public key", e);
        }
    }

    /** ES256 over authenticator data ‖ SHA-256(client data JSON), the signature DER-encoded. */
    static boolean verify(byte[] spki, byte[] authData, byte[] clientDataJson, byte[] signature) {
        try {
            Signature s = Signature.getInstance("SHA256withECDSA");
            s.initVerify(p256(spki));
            s.update(authData);
            s.update(sha256(clientDataJson));
            return s.verify(signature);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    /** Minimal CBOR (RFC 8949) reader; integers as {@link Long}. */
    static final class Cbor {
        private final byte[] data;
        private int pos;
        private int depth;

        Cbor(byte[] data, int offset) {
            this.data = data;
            this.pos = offset;
        }

        Object read() {
            if (++depth > 16) {
                throw new IllegalArgumentException("CBOR nested too deeply");
            }
            try {
                int initial = next();
                int major = initial >>> 5;
                int info = initial & 0x1f;
                if (major == 7) {
                    return switch (info) {
                        case 20 -> Boolean.FALSE;
                        case 21 -> Boolean.TRUE;
                        case 22, 23 -> null;
                        default -> throw new IllegalArgumentException("unsupported CBOR simple value " + info);
                    };
                }
                long n = argument(info);
                return switch (major) {
                    case 0 -> n;
                    case 1 -> -1 - n;
                    case 2 -> bytes(n);
                    case 3 -> new String(bytes(n), StandardCharsets.UTF_8);
                    case 4 -> {
                        List<Object> list = new ArrayList<>();
                        long items = count(n);
                        for (long i = 0; i < items; i++) {
                            list.add(read());
                        }
                        yield list;
                    }
                    case 5 -> {
                        Map<Object, Object> map = new LinkedHashMap<>();
                        long items = count(n);
                        for (long i = 0; i < items; i++) {
                            map.put(read(), read());
                        }
                        yield map;
                    }
                    default -> throw new IllegalArgumentException("unsupported CBOR type " + major);
                };
            } finally {
                depth--;
            }
        }

        private int next() {
            if (pos >= data.length) {
                throw new IllegalArgumentException("CBOR ends early");
            }
            return data[pos++] & 0xff;
        }

        private long argument(int info) {
            if (info < 24) {
                return info;
            }
            int size = switch (info) {
                case 24 -> 1;
                case 25 -> 2;
                case 26 -> 4;
                case 27 -> 8;
                default -> throw new IllegalArgumentException("unsupported CBOR length " + info);
            };
            long value = 0;
            for (int i = 0; i < size; i++) {
                value = (value << 8) | next();
            }
            if (value < 0) {
                throw new IllegalArgumentException("CBOR value too large");
            }
            return value;
        }

        private long count(long n) {
            if (n > data.length - pos) {
                throw new IllegalArgumentException("CBOR count too large");
            }
            return n;
        }

        private byte[] bytes(long n) {
            if (n > data.length - pos) {
                throw new IllegalArgumentException("CBOR string too long");
            }
            byte[] out = Arrays.copyOfRange(data, pos, pos + (int) n);
            pos += (int) n;
            return out;
        }
    }
}
