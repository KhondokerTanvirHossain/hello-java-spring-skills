package com.elioo.audit.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Period;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/**
 * {@code elioo.audit.retention} and {@code elioo.activity.retention}, bound as Boot binds them: both are periods, so
 * {@code 6m} is six months in either, and a value under its floor refuses the start, naming the property.
 */
@DisplayName("AuditServiceProperties retentions")
class RetentionPropertiesTest {

    private static AuditServiceProperties bind(String auditRetention, String activityRetention) {
        Map<String, String> properties = new HashMap<>();
        properties.put("elioo.audit.retention", auditRetention);
        properties.put("elioo.audit.activity.topic", "gateway.activity.v1");
        properties.put("elioo.audit.activity.retention", activityRetention);
        return new Binder(new MapConfigurationPropertySource(properties))
                .bind("elioo.audit", AuditServiceProperties.class).get();
    }

    @Test
    @DisplayName("both retentions are periods: 6m is six months, 180d is 180 days, 7y is seven years")
    void bothRetentionsArePeriods() {
        AuditServiceProperties defaults = bind("7y", "180d");
        AuditServiceProperties months = bind("13m", "6m");

        assertThat(defaults.retention()).isEqualTo(Period.ofYears(7));
        assertThat(defaults.activity().retention()).isEqualTo(Period.ofDays(180));
        assertThat(months.retention()).isEqualTo(Period.ofMonths(13));
        assertThat(months.activity().retention()).isEqualTo(Period.ofMonths(6));
        assertThat(bind("365d", "31d").activity().retention()).isEqualTo(Period.ofDays(31));
    }

    @Test
    @DisplayName("an audit retention under a year refuses the start, naming elioo.audit.retention: a bare 7 is 7 days")
    void auditRetentionUnderAYearRefuses() {
        for (String value : new String[] {"7", "364d", "11m", "-7y", "0d"}) {
            assertThatThrownBy(() -> bind(value, "180d")).as(value).isInstanceOf(BindException.class)
                    .rootCause().isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("elioo.audit.retention (AUDIT_RETENTION)").hasMessageContaining("365 days");
        }
    }

    @Test
    @DisplayName("an activity retention under 31 days refuses the start, naming elioo.activity.retention: 1m can be 28 days")
    void activityRetentionUnderAMonthRefuses() {
        for (String value : new String[] {"30", "30d", "1m", "-180d", "0d"}) {
            assertThatThrownBy(() -> bind("7y", value)).as(value).isInstanceOf(BindException.class)
                    .rootCause().isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("elioo.activity.retention (ACTIVITY_RETENTION)").hasMessageContaining("31 days");
        }
    }
}
