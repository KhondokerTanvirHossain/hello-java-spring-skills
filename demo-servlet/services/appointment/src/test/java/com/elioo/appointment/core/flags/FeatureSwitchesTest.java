package com.elioo.appointment.core.flags;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.openfeature.sdk.OpenFeatureAPI;

/**
 * Switches (P41, spec §5.1): one port, several beans behind it, the flag's string value naming the
 * bean each call goes to; a missing or unknown value goes to the default.
 */
@DisplayName("FeatureSwitches")
class FeatureSwitchesTest {

    /** The port a slice declares; both variants are plain beans. */
    interface Cancellation {
        String cancel(String appointmentId);

        default String label() {
            return "cancellation:" + cancel("label");
        }
    }

    private static final Cancellation REFUND = id -> "refund " + id;
    private static final Cancellation PLAIN = id -> "plain " + id;
    private static final Map<String, Cancellation> VARIANTS = Map.of("refund", REFUND, "plain", PLAIN);
    private static final String FLAG = "meds.appointment.cancellation";

    private final FlagEngine engine = new FlagEngine(Clock.systemUTC());
    private final OpenFeatureAPI api = OpenFeatureAPI.createIsolated();
    private final Logger switchesLog = (Logger) LoggerFactory.getLogger(FeatureSwitches.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private FeatureSwitches switches;

    @BeforeEach
    void register() {
        api.setProviderAndWait("meds", new Ff4jFlagProvider(engine));
        switches = new FeatureSwitches(api.getClient("meds"), "meds");
        logged.start();
        switchesLog.addAppender(logged);
    }

    @AfterEach
    void release() {
        switchesLog.detachAppender(logged);
        api.shutdown();
    }

    private void flag(String value) {
        engine.replace(new FlagDocument(Map.of(), Map.of(FLAG, value)));
    }

    private Cancellation policy() {
        return switches.choose("appointment.cancellation", Cancellation.class, VARIANTS, "refund");
    }

    @Test
    @DisplayName("the flag <service>.<name> names the variant a call goes to")
    void variantFromFlag() {
        flag("plain");

        assertThat(policy().cancel("a1")).isEqualTo("plain a1");
        assertThat(policy().label()).isEqualTo("cancellation:plain label");
    }

    @Test
    @DisplayName("no flag: every call goes to the default, silently")
    void missingFlagUsesDefault() {
        assertThat(policy().cancel("a1")).isEqualTo("refund a1");
        assertThat(logged.list).isEmpty();
    }

    @Test
    @DisplayName("an unknown value goes to the default and is logged once, not once per call")
    void unknownValueUsesDefaultAndWarnsOnce() {
        flag("refnd");
        Cancellation policy = policy();

        for (int i = 0; i < 1_000; i++) {
            assertThat(policy.cancel("a" + i)).isEqualTo("refund a" + i);
        }

        assertThat(logged.list).hasSize(1);
        ILoggingEvent warn = logged.list.getFirst();
        assertThat(warn.getLevel()).isEqualTo(Level.WARN);
        assertThat(warn.getFormattedMessage()).contains(FLAG, "refnd", "refund").doesNotContain("a999");

        flag("plian");
        policy.cancel("b1");
        assertThat(logged.list).as("a second distinct bad value is logged once too").hasSize(2);
    }

    @Test
    @DisplayName("an unknown value is logged on one line: control characters cannot forge a log line, and it is cut at 64")
    void unknownValueIsLoggedWithoutControlCharacters() {
        flag("refnd\r\n2026-12-02 INFO forged line\u0007" + "x".repeat(100));

        assertThat(policy().cancel("a1")).isEqualTo("refund a1");

        assertThat(logged.list).singleElement().satisfies(warn -> assertThat(warn.getFormattedMessage())
                .doesNotContain("\r", "\n", "\u0007")
                .contains("value=refnd__2026-12-02 INFO forged line_")
                .doesNotContain("x".repeat(100))
                .contains("..."));
    }

    @Test
    @DisplayName("the remembered bad values are bounded: a flapping operator cannot grow them without limit")
    void rememberedBadValuesAreBounded() {
        Cancellation policy = policy();

        for (int i = 0; i < FeatureSwitches.REMEMBERED_BAD_VALUES * 3; i++) {
            flag("bad-" + i);
            policy.cancel("a1");
        }

        assertThat(switches.rememberedBadValues()).isLessThanOrEqualTo(FeatureSwitches.REMEMBERED_BAD_VALUES);
    }

    @Test
    @DisplayName("a changed flag value takes effect on the next call through the same proxy")
    void valueChangeTakesEffectOnNextCall() {
        Cancellation policy = policy();
        assertThat(policy.cancel("a1")).isEqualTo("refund a1");

        flag("plain");
        assertThat(policy.cancel("a2")).isEqualTo("plain a2");

        engine.replace(FlagDocument.empty());
        assertThat(policy.cancel("a3")).isEqualTo("refund a3");
    }

    @Test
    @DisplayName("the default must be one of the variants")
    void defaultMustBeAVariant() {
        assertThatThrownBy(() -> switches.choose("appointment.cancellation", Cancellation.class, VARIANTS, "refunds"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("refunds");
    }

    @Test
    @DisplayName("the port must be an interface and every variant must implement it")
    void portAndVariantsAreChecked() {
        @SuppressWarnings({"unchecked", "rawtypes"})
        Map<String, Cancellation> wrong = (Map) Map.of("refund", REFUND, "text", "not a cancellation");

        assertThatThrownBy(() -> switches.choose("x", String.class, Map.of("a", "a"), "a"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> switches.choose("x", Cancellation.class, wrong, "refund"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("text");
    }

    @Test
    @DisplayName("an exception from the variant reaches the caller unwrapped")
    void variantExceptionPassesThrough() {
        Cancellation failing = id -> {
            throw new IllegalStateException("closed");
        };
        Cancellation policy = switches.choose("appointment.cancellation", Cancellation.class,
                Map.of("refund", failing), "refund");

        assertThatThrownBy(() -> policy.cancel("a1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("closed");
    }

    @Test
    @DisplayName("toString, equals and hashCode answer for the proxy, without asking the flag")
    void objectMethodsAreNotRouted() {
        Cancellation policy = policy();
        Cancellation other = policy();

        assertThat(policy.toString()).contains(FLAG, "Cancellation");
        assertThat(policy.equals(policy)).isTrue();
        assertThat(policy.equals(other)).isFalse();
        assertThat(policy.equals(REFUND)).isFalse();
        assertThat(policy.hashCode()).isEqualTo(policy.hashCode());
        assertThat(logged.list).isEmpty();
    }

    @Test
    @DisplayName("registered() lists every chosen switch by full name, with sorted variants and the default")
    void registeredListsEveryChosenSwitch() {
        assertThat(switches.registered()).isEmpty();

        policy();
        switches.choose("billing.mode", Cancellation.class, Map.of("b", REFUND, "a", PLAIN), "b");
        policy();

        assertThat(switches.registered()).containsExactly(
                new FlagRegistration.Switch("meds.appointment.cancellation", java.util.List.of("plain", "refund"),
                        "refund"),
                new FlagRegistration.Switch("meds.billing.mode", java.util.List.of("a", "b"), "b"));
    }
}
