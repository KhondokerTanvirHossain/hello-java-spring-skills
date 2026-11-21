package {{root}}.integration.security;

import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import java.util.Map;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

import {{root}}.core.security.CallerArgumentResolver;

/** A test-only endpoint that answers with the resolved caller, so the kit's security runs without a slice. */
@TestConfiguration
public class WhoAmIRoute {

    public static final String PATH = "/api/v1/test/whoami";

    @Bean
    public RouterFunction<ServerResponse> whoAmI() {
        return route().GET(PATH, request -> CallerArgumentResolver.from(request)
                        .flatMap(caller -> ServerResponse.ok().bodyValue(
                                Map.of("userId", caller.userId(), "roles", caller.roles()))))
                .build();
    }
}
