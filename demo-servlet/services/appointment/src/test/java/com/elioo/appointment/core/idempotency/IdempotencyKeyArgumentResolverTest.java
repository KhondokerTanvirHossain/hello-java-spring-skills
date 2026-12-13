package com.elioo.appointment.core.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.servlet.HandlerMapping;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import tools.jackson.databind.json.JsonMapper;

/**
 * The {@link IdempotencyKey} a controller receives (P44): the header checked, the caller's subject
 * as the scope, and the request line read from what the handler mapping matched.
 */
@DisplayName("IdempotencyKeyArgumentResolver")
class IdempotencyKeyArgumentResolverTest {

    private static final String PATTERN = "/api/v1/things/kit-a/groups/{groupId}/probes";
    private static final Map<String, String> PATH_VARIABLES = Map.of("groupId", "00000000-0000-7000-8000-000000000001");

    private final RequestFingerprint fingerprints = new RequestFingerprint(JsonMapper.builder().build());
    private final IdempotencyKeyArgumentResolver resolver = new IdempotencyKeyArgumentResolver(fingerprints);
    private final MockHttpServletRequest request =
            new MockHttpServletRequest("POST", "/api/v1/things/kit-a/groups/00000000-0000-7000-8000-000000000001/probes");

    record Command(String label, int count) { }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @SuppressWarnings("unused")
    private void handler(IdempotencyKey key, String other) {
    }

    private MethodParameter parameter(int index) throws Exception {
        return new MethodParameter(getClass().getDeclaredMethod("handler", IdempotencyKey.class, String.class), index);
    }

    private IdempotencyKey resolve() throws Exception {
        return (IdempotencyKey) resolver.resolveArgument(parameter(0), null, new ServletWebRequest(request), null);
    }

    private static void signIn(String subject) {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                subject, null, AuthorityUtils.createAuthorityList("ROLE_KIT-A")));
    }

    private void assertRefused(ErrorCode code, String details) {
        assertThatThrownBy(this::resolve).isInstanceOfSatisfying(AppException.class, e -> {
            assertThat(e.getErrorCode()).isEqualTo(code);
            assertThat(e.getDetails()).isEqualTo(details);
        });
    }

    @Test
    @DisplayName("supports an IdempotencyKey parameter only")
    void supportsTheKeyOnly() throws Exception {
        assertThat(resolver.supportsParameter(parameter(0))).isTrue();
        assertThat(resolver.supportsParameter(parameter(1))).isFalse();
    }

    @Test
    @DisplayName("no Idempotency-Key header is 400 FIELD_REQUIRED naming the header")
    void missingKeyIsFieldRequired() {
        signIn("user-a");

        assertRefused(ErrorCode.FIELD_REQUIRED, "Missing header: Idempotency-Key");
    }

    @Test
    @DisplayName("a header of another form is 400 FIELD_INVALID naming the header, never its value")
    void malformedKeyIsFieldInvalid() {
        signIn("user-a");
        request.addHeader(IdempotencyKey.HEADER, "has space");

        assertRefused(ErrorCode.FIELD_INVALID, "Invalid header: Idempotency-Key");
    }

    @Test
    @DisplayName("no caller, or Spring's anonymous one, is 401 AUTH_REQUIRED: a key has no scope without a subject")
    void noCallerIsAuthRequired() {
        request.addHeader(IdempotencyKey.HEADER, "key-1");

        assertRefused(ErrorCode.AUTH_REQUIRED, null);

        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken("key", "anonymousUser",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));

        assertRefused(ErrorCode.AUTH_REQUIRED, null);
    }

    @Test
    @DisplayName("reads the subject as the scope, and the method, route pattern and path variables into the fingerprint")
    void readsScopeMethodPatternAndPathVariables() throws Exception {
        signIn("user-a");
        request.addHeader(IdempotencyKey.HEADER, "key-1");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, PATTERN);
        request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, PATH_VARIABLES);
        Command command = new Command("a", 2);

        IdempotencyKey key = resolve().withCommand(command);

        assertThat(key.scope()).isEqualTo("user-a");
        assertThat(key.key()).isEqualTo("key-1");
        assertThat(key.fingerprint()).isEqualTo(fingerprints.of("POST", PATTERN, PATH_VARIABLES, command));
    }
}
