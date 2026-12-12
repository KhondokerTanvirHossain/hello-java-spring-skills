package com.elioo.appointment.core.security;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The {@code X-Subject-Ref} header (P51, R16): a tenant's API client names the person it acts for as
 * an opaque reference, and the caller's {@code userId} becomes {@code ref:<value>}. The kit trusts the
 * header with an {@code api-client} token only ({@link TenantJwtAuthenticationToken#API_CLIENT}); the
 * filters decide that, this class only says what a value may look like. A valid value is the caller's
 * subject: {@code userId=ref:<value>} is on every log line and in the baggage, as it is, not hashed
 * (GUIDE §7, accepted: P30). So the client sends an opaque id, never a name or an email. A malformed
 * or ignored value is never logged (decided: D17).
 */
public final class SubjectRef {

    /** What a subject ref adds in front of the value to make the caller's {@code userId}. */
    public static final String PREFIX = "ref:";

    /** The one WARN a request logs when a token that is not an api-client's sends the header. */
    public static final String WARNING = "X-Subject-Ref ignored: the token is not an api-client tenant's client token";

    /** The detail of the 400 {@code FIELD_INVALID} an api-client's malformed header answers with. */
    public static final String INVALID = "Invalid header: X-Subject-Ref";

    private static final Pattern VALUE = Pattern.compile("[A-Za-z0-9._-]{1,128}");

    private SubjectRef() {
    }

    /** {@code ref:<value>} when the value is 1 to 128 characters of {@code [A-Za-z0-9._-]}, else empty. */
    public static Optional<String> userIdOf(String headerValue) {
        return valid(headerValue) ? Optional.of(PREFIX + headerValue) : Optional.empty();
    }

    public static boolean valid(String headerValue) {
        return headerValue != null && VALUE.matcher(headerValue).matches();
    }
}
