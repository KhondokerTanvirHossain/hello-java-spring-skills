package {{root}}.{{feature}}.adapter.in.router;

import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import org.springdoc.core.annotations.RouterOperation;
import org.springdoc.core.annotations.RouterOperations;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

import {{root}}.core.constant.RouteNames;
import {{root}}.{{feature}}.adapter.in.handler.{{Feature}}Handler;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;

/**
 * Routes for {{Feature}} in a functional repo (GUIDE §6). Only where the repo already routes
 * functionally; otherwise use the controller template.
 *
 * <p>Paths come from the repo's own {@code RouteNames} (FILL: add
 * {@code {{FEATURE}} = "/api/v1/{{service}}/{{role}}/{{resource}}"} there). Literal paths are
 * registered before {@code {variable}} paths. Who may call is the security chain's job (GUIDE §6);
 * a role check for a group of routes goes in {@code .before(...)}. Errors reach
 * GlobalExceptionHandler; nothing here handles them.
 *
 * <p>A handler's parameters are not visible to the API docs, so the create's required
 * {@code Idempotency-Key} header (GUIDE §6, accepted: P44) is stated on its operation here; springdoc
 * reads an operation given here only when it has an {@code operationId}.
 */
@Configuration
public class {{Feature}}Router {

    @Bean
    @RouterOperations({
        @RouterOperation(path = RouteNames.{{FEATURE}}, method = RequestMethod.POST,
            beanClass = {{Feature}}Handler.class, beanMethod = "create",
            operation = @Operation(operationId = "create", parameters = @Parameter(in = ParameterIn.HEADER,
                name = "Idempotency-Key", required = true,
                description = "A UUID per user action; resend the same one on a retry"))),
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
                .build();
    }
}
