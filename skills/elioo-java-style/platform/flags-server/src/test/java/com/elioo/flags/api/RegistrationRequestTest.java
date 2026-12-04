package com.elioo.flags.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.elioo.flags.api.RegistrationRequest.Route;
import com.elioo.flags.api.RegistrationRequest.Switch;

@DisplayName("Registration request validation")
class RegistrationRequestTest {

    private static final String SERVICE = "appointments";
    private static final Route ROUTE = new Route("route.GET./api/v1/appointments", true);
    private static final Switch SWITCH = new Switch("appointments.cancellation", List.of("plain", "refund"), "plain");

    private static RegistrationRequest request(String service, List<Route> routes, List<Switch> switches) {
        return new RegistrationRequest(service, routes, switches);
    }

    @Test
    @DisplayName("a well-formed request has no violation, and empty lists are allowed")
    void validRequestHasNoViolation() {
        assertThat(request(SERVICE, List.of(ROUTE), List.of(SWITCH)).violations()).isEmpty();
        assertThat(request(SERVICE, List.of(), List.of()).violations()).isEmpty();
    }

    @ParameterizedTest(name = "\"{0}\"")
    @ValueSource(strings = {"", "Appointments", "1meds", "-meds", "meds_x", "meds.x", "meds x",
        "a123456789012345678901234567890123456789012345678901234567890123"})
    @DisplayName("the service must be a group name: a lower-case letter, then up to 62 of a-z, 0-9 and -")
    void serviceMustBeAGroupName(String service) {
        assertThat(request(service, List.of(), List.of()).violations()).singleElement().asString()
                .startsWith("service: ");
        assertThat(request(null, List.of(), List.of()).violations()).singleElement().asString()
                .startsWith("service: ");
        assertThat(request("a12345678901234567890123456789012345678901234567890123456789012", List.of(), List.of())
                .violations()).as("63 characters").isEmpty();
    }

    @Test
    @DisplayName("routes and switches may be empty but not null")
    void listsMustNotBeNull() {
        assertThat(request(SERVICE, null, null).violations())
                .containsExactly("routes: must not be null", "switches: must not be null");
    }

    @Test
    @DisplayName("a route flag must start with route. and say whether it is released")
    void flagMustStartWithRoute() {
        List<Route> routes = Arrays.asList(new Route("appointments.GET./x", true), new Route(null, true),
                new Route("route.GET./y", null), null);

        assertThat(request(SERVICE, routes, List.of()).violations()).containsExactly(
                "routes[0].flag: must start with route.",
                "routes[1].flag: must start with route.",
                "routes[2].released: must not be null",
                "routes[3]: must not be null");
    }

    @Test
    @DisplayName("a route flag longer than the 100-character uid column is refused (Review Focus 2)")
    void flagLongerThanTheUidColumnIsRefused() {
        String hundred = "route." + "x".repeat(94);

        assertThat(request(SERVICE, List.of(new Route(hundred, true)), List.of()).violations()).isEmpty();
        assertThat(request(SERVICE, List.of(new Route(hundred + "x", true)), List.of()).violations())
                .containsExactly("routes[0].flag: longer than 100 characters");
    }

    @Test
    @DisplayName("a switch must be named <service>. and fit the 100-character name column")
    void switchMustStartWithTheService() {
        String hundred = SERVICE + "." + "x".repeat(100 - SERVICE.length() - 1);
        List<Switch> switches = Arrays.asList(new Switch("billing.cancellation", List.of("a"), "a"),
                new Switch("appointmentsx", List.of("a"), "a"), new Switch(null, List.of("a"), "a"),
                new Switch(hundred, List.of("a"), "a"), new Switch(hundred + "x", List.of("a"), "a"), null);

        assertThat(request(SERVICE, List.of(), switches).violations()).containsExactly(
                "switches[0].name: must start with the service and a dot",
                "switches[1].name: must start with the service and a dot",
                "switches[2].name: must start with the service and a dot",
                "switches[4].name: longer than 100 characters",
                "switches[5]: must not be null");
    }

    @Test
    @DisplayName("the default must be one of the variants, and a switch needs at least one variant")
    void defaultMustBeAVariant() {
        List<Switch> switches = List.of(new Switch("appointments.a", List.of("plain", "refund"), "other"),
                new Switch("appointments.b", List.of("plain"), null),
                new Switch("appointments.c", List.of(), "plain"),
                new Switch("appointments.d", null, "plain"));

        assertThat(request(SERVICE, List.of(), switches).violations()).containsExactly(
                "switches[0].default: must be one of the variants",
                "switches[1].default: must be one of the variants",
                "switches[2].variants: must not be empty",
                "switches[3].variants: must not be empty");
    }

    @Test
    @DisplayName("a variant with a comma, a blank one or one over 255 characters is refused")
    void variantWithACommaIsRefused() {
        List<String> variants = Arrays.asList("plain", "a,b", " ", null, "v".repeat(256), "v".repeat(255));

        assertThat(request(SERVICE, List.of(), List.of(new Switch("appointments.a", variants, "plain"))).violations())
                .containsExactly(
                        "switches[0].variants[1]: must not contain a comma",
                        "switches[0].variants[2]: must not be blank",
                        "switches[0].variants[3]: must not be blank",
                        "switches[0].variants[4]: longer than 255 characters");
    }

    @Test
    @DisplayName("a variant with a space at either end is refused: ff4j trims fixed values when it reads them")
    void variantWithAnOuterSpaceIsRefused() {
        List<String> variants = List.of("plain", " lead", "trail ", "\ttab", "in side");

        assertThat(request(SERVICE, List.of(), List.of(new Switch("appointments.a", variants, "plain"))).violations())
                .containsExactly(
                        "switches[0].variants[1]: must not start or end with a space",
                        "switches[0].variants[2]: must not start or end with a space",
                        "switches[0].variants[3]: must not start or end with a space");
    }

    @Test
    @DisplayName("variants over the 1000-character column as ff4j stores them (\"a, b\") are refused (Review Focus 2)")
    void fixedValuesOver1000CharactersAreRefused() {
        // ff4j stores "a, b": 249 + 249 + 248 + 248 characters and 3 separators of 2 is 1000, the most the column holds.
        List<String> fits = new ArrayList<>(List.of("a".repeat(249), "b".repeat(249), "c".repeat(248),
                "d".repeat(248)));
        List<String> over = new ArrayList<>(fits);
        over.set(3, "d".repeat(249));

        assertThat(String.join(", ", fits)).hasSize(1000);
        assertThat(request(SERVICE, List.of(), List.of(new Switch("appointments.a", fits, fits.get(0)))).violations())
                .isEmpty();
        assertThat(request(SERVICE, List.of(), List.of(new Switch("appointments.a", over, over.get(0)))).violations())
                .containsExactly("switches[0].variants: longer than 1000 characters as stored");
        // Joined with a bare comma, the over case would be 999 characters: the count must be ff4j's.
        assertThat(String.join(",", over)).hasSize(998);
    }

    @Test
    @DisplayName("a route flag, a switch or a variant named twice is refused")
    void duplicatesAreRefused() {
        List<Route> routes = List.of(ROUTE, new Route(ROUTE.flag(), false));
        List<Switch> switches = List.of(SWITCH, new Switch(SWITCH.name(), List.of("x", "y", "x"), "x"));

        assertThat(request(SERVICE, routes, switches).violations()).containsExactly(
                "routes[1].flag: duplicate",
                "switches[1].name: duplicate",
                "switches[1].variants[2]: duplicate");
    }

    @Test
    @DisplayName("a route flag may hold any character a path pattern uses: { } * . - _ / : ~ + ( ) [ ] = ? ! ; @ $ , and |")
    void routeFlagAdmitsPathPatternCharacters() {
        List<Route> routes = List.of(new Route("route.GET./api/v1/appointment/patient/doctors/{id}", true),
                new Route("route.POST./api/v1/files/**", false), new Route("route.GET./a-b_c/{id:[0-9]+}/x~y.z", true),
                new Route("route.PUT./api/v1/a+b/(c)/d=e?f!g;h@i$j,k|l", true));

        assertThat(request(SERVICE, routes, List.of()).violations()).isEmpty();
    }

    @ParameterizedTest(name = "character {index}")
    @ValueSource(strings = {"<", ">", "\"", "'", "\\", "&", "`", "\n", "\u0000", "\u007f"})
    @DisplayName("a route flag with markup, a quote, a backslash or a control character is refused: ff4j's console writes it into HTML")
    void routeFlagWithMarkupIsRefused(String character) {
        Route route = new Route("route.GET./x" + character + "y", true);

        assertThat(request(SERVICE, List.of(route), List.of()).violations())
                .containsExactly("routes[0].flag: " + RegistrationRequest.UNSAFE_RULE);
    }

    @ParameterizedTest(name = "character {index}")
    @ValueSource(strings = {"<", ">", "\"", "'", "\\", "&", "`", "\n", "\u0000", "\u007f"})
    @DisplayName("a switch name with markup, a quote, a backslash or a control character is refused")
    void switchNameWithMarkupIsRefused(String character) {
        Switch item = new Switch(SERVICE + ".x" + character + "y", List.of("a"), "a");

        assertThat(request(SERVICE, List.of(), List.of(item)).violations())
                .containsExactly("switches[0].name: " + RegistrationRequest.UNSAFE_RULE);
    }

    @ParameterizedTest(name = "character {index}")
    @ValueSource(strings = {"<", ">", "\"", "'", "\\", "&", "`", "\n", "\u0000", "\u007f"})
    @DisplayName("a variant with markup, a quote, a backslash or a control character is refused")
    void variantWithMarkupIsRefused(String character) {
        Switch item = new Switch(SERVICE + ".a", List.of("plain", "x" + character + "y"), "plain");

        assertThat(request(SERVICE, List.of(), List.of(item)).violations())
                .containsExactly("switches[0].variants[1]: " + RegistrationRequest.UNSAFE_RULE);
    }

    @Test
    @DisplayName("a script in a route flag, a switch name or a variant is refused, and no violation repeats it")
    void scriptIsRefusedWithoutEcho() {
        String script = "<img src=x onerror=alert(1)>";
        List<Route> routes = List.of(new Route("route.x\"><img src=x onerror=alert(1)>", true));
        List<Switch> switches = List.of(new Switch(SERVICE + "." + script, List.of(script), script));

        List<String> violations = request(SERVICE, routes, switches).violations();

        assertThat(violations).containsExactly(
                "routes[0].flag: " + RegistrationRequest.UNSAFE_RULE,
                "switches[0].name: " + RegistrationRequest.UNSAFE_RULE,
                "switches[0].variants[0]: " + RegistrationRequest.UNSAFE_RULE);
        assertThat(violations).allSatisfy(violation -> assertThat(violation).doesNotContain("img", "onerror", "alert"));
    }

    @Test
    @DisplayName("no violation repeats a submitted value")
    void violationsNeverEchoValues() {
        String secretish = "route.GET./api/v1/secret-" + "s".repeat(100);
        List<Switch> switches = List.of(new Switch("other.secret-name", List.of("secret,variant"), "secret-default"));

        List<String> violations = request("Secret-Service", List.of(new Route(secretish, true)), switches).violations();

        assertThat(violations).isNotEmpty();
        assertThat(violations).allSatisfy(violation -> assertThat(violation).doesNotContainIgnoringCase("secret"));
    }
}
