package com.elioo.gateway.tenant;

import java.net.InetSocketAddress;
import java.util.Optional;

import org.springframework.core.Ordered;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.elioo.gateway.core.security.SecurityErrorWriter;
import com.elioo.gateway.core.validation.ErrorCode;
import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.route.RouteTarget;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Tells tenant hosts and route groups on the app host. A request to a host nobody knows, or to a non-public route
 * no group holds, loses its route target and ends 404 like an unknown path, with no token check. Does nothing on
 * the auth host.
 *
 * <p>Sign-in start (R18): {@code /oauth2/authorization/**}, and the tenant-code page {@code /sign-in}, are 404 on a
 * host nobody knows (a removed tenant's host is one). On a tenant's host, a sign-in start for a tenant that is not
 * active is refused: {@code provisioning} 503 {@code TENANT_NOT_READY}, {@code suspended} or {@code offboarding} 403
 * {@code TENANT_SUSPENDED}. On a host that is no tenant's, {@code tenant-<slug>} asked directly is 404 unless that
 * tenant is active, as for a slug nobody owns, so the tenant-code page's way in tells no one which tenants exist.
 * The callback and logout are never refused here: a suspended tenant's sessions still refresh and log out (R23).
 */
@Slf4j
public class TenantRouteFilter implements WebFilter, Ordered {

    private static final String SIGN_IN_START = "/oauth2/authorization/";
    private static final String TENANT_CODE_PAGE = "/sign-in";

    private final TenantDirectory directory;
    private final RouteGroups groups;
    private final SecurityErrorWriter writer;

    public TenantRouteFilter(TenantDirectory directory, RouteGroups groups, SecurityErrorWriter writer) {
        this.directory = directory;
        this.groups = groups;
        this.writer = writer;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (Boolean.TRUE.equals(exchange.getAttribute(GatewayAttributes.AUTH_HOST))) {
            return chain.filter(exchange);
        }
        String hostName = hostName(exchange);
        Optional<TenantRecord> tenant = directory.byHost(hostName);
        tenant.ifPresent(record -> exchange.getAttributes().put(GatewayAttributes.HOST_TENANT, record));
        boolean knownHost = groups.knownHost(hostName, tenant.isPresent());
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        if (path.startsWith(SIGN_IN_START) || path.equals(TENANT_CODE_PAGE)) {
            Optional<Mono<Void>> refused = refuseSignIn(exchange, path, knownHost, tenant);
            if (refused.isPresent()) {
                return refused.get();
            }
        }
        if (!knownHost) {
            exchange.getAttributes().remove(GatewayAttributes.ROUTE_TARGET);
            return chain.filter(exchange);
        }
        Object target = exchange.getAttribute(GatewayAttributes.ROUTE_TARGET);
        if (target instanceof RouteTarget chosen && !chosen.publicRoute()) {
            Optional<RouteGroup> group =
                    groups.match(hostName, tenant.isPresent(), exchange.getRequest().getPath().value());
            if (group.isPresent()) {
                exchange.getAttributes().put(GatewayAttributes.ROUTE_GROUP, group.get());
            } else {
                exchange.getAttributes().remove(GatewayAttributes.ROUTE_TARGET);
            }
        }
        return chain.filter(exchange);
    }

    private Optional<Mono<Void>> refuseSignIn(ServerWebExchange exchange, String path, boolean knownHost,
            Optional<TenantRecord> hostTenant) {
        if (!knownHost) {
            return Optional.of(notFound(exchange));
        }
        if (!path.startsWith(SIGN_IN_START)) {
            return Optional.empty();
        }
        if (hostTenant.isPresent()) {
            return switch (hostTenant.get().status()) {
                case ACTIVE -> Optional.empty();
                case PROVISIONING -> Optional.of(writer.write(exchange, ErrorCode.TENANT_NOT_READY));
                case SUSPENDED, OFFBOARDING -> Optional.of(writer.write(exchange, ErrorCode.TENANT_SUSPENDED));
                case REMOVED -> Optional.of(notFound(exchange));
            };
        }
        Optional<String> slug = TenantClientRegistrations.slugOf(path.substring(SIGN_IN_START.length()));
        if (slug.isPresent() && directory.bySlug(slug.get()).filter(t -> t.status() == TenantStatus.ACTIVE).isEmpty()) {
            return Optional.of(notFound(exchange));
        }
        return Optional.empty();
    }

    private Mono<Void> notFound(ServerWebExchange exchange) {
        log.warn("Request refused at {}: 404", exchange.getRequest().getPath().value());
        return writer.respondStatus(exchange, 404);
    }

    /** The Host header's name without its port; the directory and the groups compare it without regard to case. */
    private static String hostName(ServerWebExchange exchange) {
        InetSocketAddress host = exchange.getRequest().getHeaders().getHost();
        return host == null ? null : host.getHostString();
    }

    /** After {@code RouteResolveFilter} (+5) has put the route target, before the token check. */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 12;
    }
}
