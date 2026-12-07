package com.elioo.gateway.limit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ClientKeysTest {

    @Test
    void oneClientHasOneKeyWhateverTheSpelling() {
        assertThat(ClientKeys.canonical("::1")).isEqualTo(ClientKeys.canonical("0:0:0:0:0:0:0:1"));
        assertThat(ClientKeys.canonical("2001:DB8::1")).isEqualTo(ClientKeys.canonical("2001:db8:0:0:0:0:0:1"));
        assertThat(ClientKeys.canonical("::ffff:10.1.2.3")).isEqualTo(ClientKeys.canonical("10.1.2.3"));
        assertThat(ClientKeys.canonical("10.1.2.3")).isEqualTo("10.1.2.3");
    }

    @Test
    void whatIsNotALiteralAddressIsUnknownAndNeverLookedUp() {
        assertThat(ClientKeys.canonical(null)).isEqualTo("unknown");
        assertThat(ClientKeys.canonical("example.org")).isEqualTo("unknown");
        assertThat(ClientKeys.canonical("1.2.3.4, 5.6.7.8")).isEqualTo("unknown");
        assertThat(ClientKeys.canonical("::1%eth0")).isEqualTo("unknown");
    }
}
