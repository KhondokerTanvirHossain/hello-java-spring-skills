package com.elioo.gateway.tenant;

import java.net.URI;
import java.util.Optional;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

import com.elioo.gateway.auth.keycloak.KeycloakEndpoints;
import com.elioo.gateway.edge.GatewayAttributes;

import reactor.core.publisher.Mono;

/**
 * The tenant-code page (R19), for systems without a subdomain per tenant; off unless
 * {@code elioo.gateway.tenancy.sign-in.tenant-code-page=true}. {@code GET /sign-in} on a host that is no tenant's
 * (an unknown host is 404 before this, in {@link TenantRouteFilter}) asks for the tenant code, which is the slug.
 * With {@code ?tenant=<code>}: an active tenant in mode {@code realm} is sent to its sign-in; anything else gets the
 * same page with one alert, whatever the reason, so the page cannot be used to find tenants. The value the caller
 * sent is never written into the page.
 */
@Configuration(value = "tenantCodePageConfig", proxyBeanMethods = false)
@ConditionalOnProperty(name = "elioo.tenancy.enabled", havingValue = "true")
@ConditionalOnProperty(name = "elioo.gateway.tenancy.sign-in.tenant-code-page", havingValue = "true")
@ConditionalOnProperty(name = "elioo.gateway.auth.provider", havingValue = "keycloak", matchIfMissing = true)
public final class TenantCodePage {

    static final String PATH = "/sign-in";
    private static final String PARAMETER = "tenant";
    private static final String CONTENT_TYPE = "text/html; charset=utf-8";
    private static final String HEAD = "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>Sign in</title>"
            + "</head><body>";
    private static final String ALERT = "<p role=\"alert\">Unknown tenant code.</p>";
    private static final String FORM = "<form method=\"get\" action=\"/sign-in\"><label for=\"tenant\">Tenant code</label>"
            + "<input id=\"tenant\" name=\"tenant\" required pattern=\"[a-z][a-z0-9-]{1,30}\" autocomplete=\"organization\">"
            + "<button type=\"submit\">Continue</button></form></body></html>";
    private static final String PAGE = HEAD + FORM;
    private static final String UNKNOWN = HEAD + ALERT + FORM;

    @Bean
    RouterFunction<ServerResponse> tenantCodePage(TenantDirectory directory, KeycloakEndpoints shared) {
        return RouterFunctions.route(RequestPredicates.GET(PATH)
                .and(request -> request.attribute(GatewayAttributes.HOST_TENANT).isEmpty()),
                request -> answer(request, directory, shared.realm()));
    }

    private static Mono<ServerResponse> answer(ServerRequest request, TenantDirectory directory,
            String sharedRealm) {
        Optional<String> code = request.queryParam(PARAMETER);
        if (code.isEmpty()) {
            return page(PAGE);
        }
        Optional<String> slug = TenantClientRegistrations.slugOf(TenantClientRegistrations.PREFIX + code.get());
        boolean signsIn = slug.flatMap(directory::bySlug)
                .filter(tenant -> tenant.status() == TenantStatus.ACTIVE)
                .filter(tenant -> TenantClientRegistrations.signsInByRealm(tenant, directory, sharedRealm))
                .isPresent();
        if (!signsIn) {
            return page(UNKNOWN);
        }
        return ServerResponse.status(HttpStatus.FOUND)
                .location(URI.create("/oauth2/authorization/" + TenantClientRegistrations.PREFIX + slug.get()))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .build();
    }

    private static Mono<ServerResponse> page(String body) {
        return ServerResponse.ok()
                .header(HttpHeaders.CONTENT_TYPE, CONTENT_TYPE)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .bodyValue(body);
    }
}
