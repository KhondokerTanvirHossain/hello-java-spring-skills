package com.elioo.appointment.core.flags;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/**
 * What a service tells the flags server about itself (P47, spec §5.4): the route flags its
 * {@code @Unreleased} gates know and the switches {@link FeatureSwitches} made, in a fixed order so
 * the same service always sends the same bytes. Sent as {@code POST /flags/registrations}.
 *
 * @param service  the service name; the group its route flags are created in
 * @param routes   every gated route, once, sorted by flag
 * @param switches every switch, once, sorted by name
 */
public record FlagRegistration(String service, List<Route> routes, List<Switch> switches) {

    /** The server's path, under the base URL. */
    public static final String PATH = "/flags/registrations";

    public FlagRegistration {
        routes = routes.stream().distinct().sorted(Comparator.comparing(Route::flag)).toList();
        switches = switches.stream().distinct().sorted(Comparator.comparing(Switch::name)).toList();
    }

    /**
     * A route flag.
     *
     * @param flag     {@code route.<METHOD>.<path>}
     * @param released whether the route is released in code (not {@code @Unreleased})
     */
    public record Route(String flag, boolean released) {
    }

    /**
     * A switch.
     *
     * @param name           {@code <service>.<name>}, the full flag name
     * @param variants       the variant names, sorted and distinct
     * @param defaultVariant the variant used when the flag is missing
     */
    public record Switch(String name, List<String> variants, String defaultVariant) {

        public Switch {
            variants = variants.stream().distinct().sorted().toList();
        }
    }

    /** The JSON the server binds; no spaces, so a variant is never padded. */
    public String toJson() {
        String routeJson = routes.stream()
                .map(route -> "{\"flag\":" + quote(route.flag()) + ",\"released\":" + route.released() + "}")
                .collect(Collectors.joining(",", "[", "]"));
        String switchJson = switches.stream()
                .map(each -> "{\"name\":" + quote(each.name()) + ",\"variants\":"
                        + each.variants().stream().map(FlagRegistration::quote)
                                .collect(Collectors.joining(",", "[", "]"))
                        + ",\"default\":" + quote(each.defaultVariant()) + "}")
                .collect(Collectors.joining(",", "[", "]"));
        return "{\"service\":" + quote(service) + ",\"routes\":" + routeJson + ",\"switches\":" + switchJson + "}";
    }

    private static String quote(String text) {
        StringBuilder json = new StringBuilder(text.length() + 2).append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> json.append("\\\"");
                case '\\' -> json.append("\\\\");
                case '\n' -> json.append("\\n");
                case '\r' -> json.append("\\r");
                case '\t' -> json.append("\\t");
                default -> {
                    if (c < 0x20) {
                        json.append(String.format("\\u%04x", (int) c));
                    } else {
                        json.append(c);
                    }
                }
            }
        }
        return json.append('"').toString();
    }
}
