package {{root}}.{{feature}}.adapter.in.router;

import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import org.springdoc.core.annotations.RouterOperation;
import org.springdoc.core.annotations.RouterOperations;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

import {{root}}.core.constant.RouteNames;
import {{root}}.core.filters.HeaderNames;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{feature}}.adapter.in.handler.{{Feature}}Handler;

/**
 * Routes for {{Feature}} in a functional repo (GUIDE §6). Only where the repo already routes
 * functionally; otherwise use the controller template.
 *
 * <p>Paths come from the repo's own {@code RouteNames} (FILL: add
 * {@code {{FEATURE}} = "/api/v1/{{service}}/{{role}}/{{resource}}"} there). Literal paths are
 * registered before {@code {variable}} paths. Group checks run in {@code .before(...)}.
 * Errors reach the repo's one {@code WebExceptionHandler}; nothing here handles them.
 */
@Configuration
public class {{Feature}}Router {

    @Bean
    @RouterOperations({
        @RouterOperation(path = RouteNames.{{FEATURE}}, method = RequestMethod.POST,
            beanClass = {{Feature}}Handler.class, beanMethod = "create"),
        @RouterOperation(path = RouteNames.{{FEATURE}}, method = RequestMethod.GET,
            beanClass = {{Feature}}Handler.class, beanMethod = "listOwn"),
        @RouterOperation(path = RouteNames.{{FEATURE}} + "/{id}", method = RequestMethod.GET,
            beanClass = {{Feature}}Handler.class, beanMethod = "getOwn")
    })
    public RouterFunction<ServerResponse> {{featureCamel}}Routes({{Feature}}Handler handler) {
        return route()
                .POST(RouteNames.{{FEATURE}}, handler::create)
                .GET(RouteNames.{{FEATURE}}, handler::listOwn)
                // literal paths first, then {variable} paths, e.g.:
                // .GET(RouteNames.{{FEATURE}} + "/latest", handler::latest)
                .GET(RouteNames.{{FEATURE}} + "/{id}", handler::getOwn)
                .before({{Feature}}Router::requireIdentity)
                .build();
    }

    /** The group check: every route here needs the identity the edge injects. */
    private static ServerRequest requireIdentity(ServerRequest request) {
        if (request.headers().firstHeader(HeaderNames.IDENTITY) == null) {
            throw new AppException(ErrorCode.AUTH_FORBIDDEN);
        }
        return request;
    }
}
