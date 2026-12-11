package com.gatar.recipedealer.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** The minimal CBOR reader and COSE conversion of {@link WebAuthn}. */
class WebAuthnTest {

    @Test
    void readsTheCborOfAnAttestationObject() {
        // {"fmt": "none", "attStmt": {}, "authData": h'0102'}, then [1, -7, true]
        byte[] map = HexFormat.of().parseHex("a363666d74646e6f6e656761747453746d74a06861757468446174614201028301" + "26f5");
        Object value = new WebAuthn.Cbor(map, 0).read();
        assertThat(value).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) value).get("fmt")).isEqualTo("none");
        assertThat((byte[]) ((Map<?, ?>) value).get("authData")).containsExactly(1, 2);
        assertThat(new WebAuthn.Cbor(map, map.length - 4).read()).isEqualTo(List.of(1L, -7L, true));
    }
}
