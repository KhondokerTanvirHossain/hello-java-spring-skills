package com.elioo.appointment.core.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.reactive.function.server.MockServerRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.util.pattern.PathPatternParser;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import tools.jackson.databind.json.JsonMapper;

/**
 * The {@link IdempotencyKey} a controller or a functional handler receives (P44): the header
 * checked, the caller's subject as the scope, and the request line read from what the handler
 * mapping or the router matched.
 */
@DisplayName("IdempotencyKeyArgumentResolver")
class IdempotencyKeyArgumentResolverTest {

    private static final String PATTERN = "/api/v1/things/kit-a/groups/{groupId}/probes";
    private static final String PATH = "/api/v1/things/kit-a/groups/00000000-0000-7000-8000-000000000001/probes";
    private static final Map<String, String> PATH_VARIABLES = Map.of("groupId", "00000000-0000-7000-8000-000000000001");

    private final RequestFingerprint fingerprints = new RequestFingerprint(JsonMapper.builder().build());
    private final IdempotencyKeyArgumentResolver resolver = new IdempotencyKeyArgumentResolver(fingerprints);

    record Command(String label, int count) { }

    @SuppressWarnings("unused")
    private void handler(IdempotencyKey key, String other) {
    }

    private MethodParameter parameter(int index) throws Exception {
        return new MethodParameter(getClass().getDeclaredMethod("handler", IdempotencyKey.class, String.class), index);
    }

    private static MockServerWebExchange exchange(String key) {
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.post(PATH);
        if (key != null) {
            request.header(IdempotencyKey.HEADER, key);
        }
        return MockServerWebExchange.from(request);
    }

    /**
     * A functional request as the router hands it over: the matching pattern and the path variables
     * set, and the application context that holds the {@link RequestFingerprint}.
     */
    private MockServerRequest functionalRequest(String key) {
        GenericApplicationContext context = new GenericApplicationContext();
        context.registerBean(RequestFingerprint.class, () -> fingerprints);
        context.refresh();
        return MockServerRequest.builder()
                .method(HttpMethod.POST)
                .header(IdempotencyKey.HEADER, key)
                .attribute(RouterFunctions.MATCHING_PATTERN_ATTRIBUTE, PathPatternParser.defaultInstance.parse(PATTERN))
                .pathVariables(PATH_VARIABLES)
                .exchange(MockServerWebExchange.builder(MockServerHttpRequest.post(PATH)).applicationContext(context).build())
                .build();
    }

    private Mono<IdempotencyKey> resolve(MockServerWebExchange exchange) throws Exception {
        return resolver.resolveArgument(parameter(0), null, exchange).cast(IdempotencyKey.class);
    }

    private static Authentication user(String subject) {
        return UsernamePasswordAuthenticationToken.authenticated(subject, null, AuthorityUtils.createAuthorityList("ROLE_KIT-A"));
    }

    private static <T> Mono<T> as(Authentication authentication, Mono<T> mono) {
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication));
    }

    private static void assertRefused(Mono<?> resolved, ErrorCode code, String details) {
        StepVerifier.create(resolved)
                .expectErrorSatisfies(error -> assertThat(error).isInstanceOfSatisfying(AppException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(code);
                    assertThat(e.getDetails()).isEqualTo(details);
                }))
                .verify();
    }

    @Test
    @DisplayName("supports an IdempotencyKey parameter only")
    void supportsTheKeyOnly() throws Exception {
        assertThat(resolver.supportsParameter(parameter(0))).isTrue();
        assertThat(resolver.supportsParameter(parameter(1))).isFalse();
    }

    @Test
    @DisplayName("no Idempotency-Key header is 400 FIELD_REQUIRED naming the header")
    void missingKeyIsFieldRequired() throws Exception {
        assertRefused(as(user("user-a"), resolve(exchange(null))), ErrorCode.FIELD_REQUIRED, "Missing header: Idempotency-Key");
    }

    @Test
    @DisplayName("a header of another form is 400 FIELD_INVALID naming the header, never its value")
    void malformedKeyIsFieldInvalid() throws Exception {
        assertRefused(as(user("user-a"), resolve(exchange("has space"))), ErrorCode.FIELD_INVALID,
                "Invalid header: Idempotency-Key");
    }

    @Test
    @DisplayName("no caller, or Spring's anonymous one, is 401 AUTH_REQUIRED: a key has no scope without a subject")
    void noCallerIsAuthRequired() throws Exception {
        assertRefused(resolve(exchange("key-1")), ErrorCode.AUTH_REQUIRED, null);

        Authentication anonymous = new AnonymousAuthenticationToken("key", "anonymousUser",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"));

        assertRefused(as(anonymous, resolve(exchange("key-1"))), ErrorCode.AUTH_REQUIRED, null);
        assertRefused(IdempotencyKeyArgumentResolver.from(functionalRequest("key-1")), ErrorCode.AUTH_REQUIRED, null);
    }

    @Test
    @DisplayName("reads the subject as the scope, and the method, route pattern and path variables into the fingerprint")
    void readsScopeMethodPatternAndPathVariables() throws Exception {
        MockServerWebExchange exchange = exchange("key-1");
        exchange.getAttributes().put(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, PathPatternParser.defaultInstance.parse(PATTERN));
        exchange.getAttributes().put(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, PATH_VARIABLES);
        Command command = new Command("a", 2);

        IdempotencyKey key = as(user("user-a"), resolve(exchange)).block().withCommand(command);

        assertThat(key.scope()).isEqualTo("user-a");
        assertThat(key.key()).isEqualTo("key-1");
        assertThat(key.fingerprint()).isEqualTo(fingerprints.of("POST", PATTERN, PATH_VARIABLES, command));
    }

    @Test
    @DisplayName("from(ServerRequest) reads the router's matching pattern and the request's path variables")
    void fromServerRequestReadsTheMatchingPattern() {
        MockServerRequest request = functionalRequest("key-1");
        Command command = new Command("a", 2);

        IdempotencyKey key = as(user("user-a"), IdempotencyKeyArgumentResolver.from(request)).block().withCommand(command);

        assertThat(key.scope()).isEqualTo("user-a");
        assertThat(key.key()).isEqualTo("key-1");
        assertThat(key.fingerprint()).isEqualTo(fingerprints.of("POST", PATTERN, PATH_VARIABLES, command));
    }
}
