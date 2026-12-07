package com.elioo.gateway.route;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

class RouteKeyTest {

    @Test
    void matchesItsMethodAndPattern() {
        RouteKey key = RouteKey.parse("GET /api/v2/appointment/admin/reports/**");

        assertThat(key.matches(HttpMethod.GET, "/api/v2/appointment/admin/reports/monthly/2026")).isTrue();
        assertThat(key.matches(HttpMethod.POST, "/api/v2/appointment/admin/reports/monthly")).isFalse();
        assertThat(key.matches(HttpMethod.GET, "/api/v2/appointment/admin/other")).isFalse();
        assertThat(key.text()).isEqualTo("GET /api/v2/appointment/admin/reports/**");
    }

    @Test
    void refusesAKeyThatIsNotMethodAndPattern() {
        assertThatThrownBy(() -> RouteKey.parse("FETCH /x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RouteKey.parse("/x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RouteKey.parse("GET x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RouteKey.parse("GET /a/**/b")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RouteKey.parse(null)).isInstanceOf(IllegalArgumentException.class);
    }
}
