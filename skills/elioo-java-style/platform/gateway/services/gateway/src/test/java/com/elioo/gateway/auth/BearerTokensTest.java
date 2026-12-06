package com.elioo.gateway.auth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;

class BearerTokensTest {

    private static MockServerHttpRequest withAuthorization(String... values) {
        return MockServerHttpRequest.get("/api/v2/appointment/patient/x").header(HttpHeaders.AUTHORIZATION, values)
                .build();
    }

    @Test
    void oneBearerValueGivesItsToken() {
        assertThat(BearerTokens.from(withAuthorization("Bearer eyJ.a-b_c.d~e+f/g=="))).hasValue("eyJ.a-b_c.d~e+f/g==");
        assertThat(BearerTokens.from(withAuthorization("bearer abc"))).hasValue("abc");
    }

    @Test
    void noBlankOrMalformedTokenIsEverGiven() {
        assertThat(BearerTokens.from(MockServerHttpRequest.get("/").build())).isEmpty();
        for (String value : new String[] {"", "Bearer", "Bearer ", "Bearer  ", "Bearer  abc", "Bearer a b",
            "Bearer \"abc\"", "Bearer a, Bearer b", "Basic abc", "Bearerabc", "Token abc", "Bearer =abc"}) {
            assertThat(BearerTokens.from(withAuthorization(value))).as("'%s'", value).isEmpty();
        }
    }

    @Test
    void twoAuthorizationValuesGiveNone() {
        assertThat(BearerTokens.from(withAuthorization("Bearer a", "Bearer a"))).isEmpty();
    }

    @Test
    void claimedIsAnyBearerScheme() {
        assertThat(BearerTokens.claimed(withAuthorization("Bearer abc"))).isTrue();
        assertThat(BearerTokens.claimed(withAuthorization("BEARER"))).isTrue();
        assertThat(BearerTokens.claimed(withAuthorization("Bearer "))).isTrue();
        assertThat(BearerTokens.claimed(withAuthorization("Basic abc", "Bearer abc"))).isTrue();
        assertThat(BearerTokens.claimed(withAuthorization("Basic abc"))).isFalse();
        assertThat(BearerTokens.claimed(withAuthorization("Bearerabc"))).isFalse();
        assertThat(BearerTokens.claimed(MockServerHttpRequest.get("/").build())).isFalse();
    }
}
