package com.elioo.gateway.activity;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class UserAgentsTest {

    @Test
    void androidAppGivesBuildAndPlatform() {
        assertThat(UserAgents.parse("HealthApp/2.3.1 (Android 14; Pixel 8)"))
                .isEqualTo(new ClientAgent("HealthApp/2.3.1", "Android 14"));
    }

    @Test
    void iosAppGivesBuildAndPlatform() {
        assertThat(UserAgents.parse("elioo-patient/3.8.1 (iOS 18.2; iPhone16,2)"))
                .isEqualTo(new ClientAgent("elioo-patient/3.8.1", "iOS 18.2"));
    }

    @Test
    void browsersGiveFamilyAndMajorVersion() {
        assertThat(UserAgents.parse("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 "
                + "(KHTML, like Gecko) Chrome/120.0.6099.109 Safari/537.36"))
                .isEqualTo(new ClientAgent(null, "Chrome 120"));
        assertThat(UserAgents.parse("Mozilla/5.0 (X11; Linux x86_64; rv:121.0) Gecko/20100101 Firefox/121.0"))
                .isEqualTo(new ClientAgent(null, "Firefox 121"));
        assertThat(UserAgents.parse("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 "
                + "(KHTML, like Gecko) Version/17.2 Safari/605.1.15"))
                .isEqualTo(new ClientAgent(null, "Safari 17"));
        assertThat(UserAgents.parse("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36 Edg/120.0.2210.91"))
                .isEqualTo(new ClientAgent(null, "Edge 120"));
    }

    @Test
    void emptyNullAndHugeValuesGiveNothing() {
        assertThat(UserAgents.parse("")).isEqualTo(new ClientAgent(null, null));
        assertThat(UserAgents.parse(null)).isEqualTo(new ClientAgent(null, null));
        assertThat(UserAgents.parse("x".repeat(1024))).isEqualTo(new ClientAgent(null, null));
        assertThat(UserAgents.parse("curl/8.4.0")).isEqualTo(new ClientAgent(null, null));
    }

    @Test
    void valuesAreCappedAt64() {
        ClientAgent agent = UserAgents.parse("A".repeat(32) + "/1.2.3.4 (Android " + "1.".repeat(60) + "1; x)");
        assertThat(agent.platform()).hasSizeLessThanOrEqualTo(64);
        assertThat(agent.appVersion()).hasSizeLessThanOrEqualTo(64);
    }
}
