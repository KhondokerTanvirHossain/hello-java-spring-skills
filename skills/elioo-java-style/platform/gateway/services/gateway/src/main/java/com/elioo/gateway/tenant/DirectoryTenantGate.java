package com.elioo.gateway.tenant;

import java.util.List;
import java.util.Optional;

import org.springframework.web.server.ServerWebExchange;

import com.elioo.gateway.auth.TokenVerdict;
import com.elioo.gateway.core.validation.ErrorCode;
import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.route.RouteTarget;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * The gate over the tenant directory. A request on a platform group, or on a public route (no group), is admitted with
 * no tenant. A route that needs a token and has no group is refused with 500 {@code INTERNAL_ERROR}: TenantRouteFilter
 * drops the target of such a request, so reaching here is a broken invariant, and the gate fails closed. Otherwise
 * the resolver decides, and {@code X-Subject-Ref} (Ruling R10) is relayed only for a client token on an
 * {@code api-client} group: exactly one valid value is admitted, anything else there is 400, and on any other request
 * the reference is dropped (counted, never logged).
 */
@Slf4j
public final class DirectoryTenantGate implements TenantGate {

    private final TenantResolver resolver;
    private final MeterRegistry meters;

    public DirectoryTenantGate(TenantResolver resolver, MeterRegistry meters) {
        this.resolver = resolver;
        this.meters = meters;
    }

    @Override
    public Mono<GateAnswer> decide(ServerWebExchange exchange, TokenVerdict.Active active) {
        return Mono.fromSupplier(() -> judge(exchange, active));
    }

    private GateAnswer judge(ServerWebExchange exchange, TokenVerdict.Active active) {
        RouteGroup group = exchange.getAttribute(GatewayAttributes.ROUTE_GROUP);
        if (group == null) {
            Object target = exchange.getAttribute(GatewayAttributes.ROUTE_TARGET);
            if (target instanceof RouteTarget chosen && !chosen.publicRoute()) {
                log.error("Route {} needs a token and reached the tenant gate with no route group", chosen.routeId());
                return refused(new TenantDecision.Refuse(ErrorCode.INTERNAL_ERROR, null, "no-group"));
            }
            return Admit.NONE;
        }
        if (group.platform()) {
            return Admit.NONE;
        }
        TenantRecord hostTenant = exchange.getAttribute(GatewayAttributes.HOST_TENANT);
        TenantDecision decision = resolver.resolve(group, active.claims(), Optional.ofNullable(hostTenant));
        return switch (decision) {
            case TenantDecision.Refuse refuse -> refused(refuse);
            case TenantDecision.Pass pass -> subjectRef(exchange, group, pass);
        };
    }

    private GateAnswer subjectRef(ServerWebExchange exchange, RouteGroup group, TenantDecision.Pass pass) {
        List<String> refs = exchange.getAttributeOrDefault(GatewayAttributes.SUBJECT_REFS, List.of());
        if (refs.isEmpty()) {
            return new Admit(pass.tenant(), Optional.empty());
        }
        if (group.mode() == TenantMode.API_CLIENT && pass.clientToken()) {
            if (refs.size() == 1 && TenantHeaders.SUBJECT_REF_VALUE.matcher(refs.get(0)).matches()) {
                return new Admit(pass.tenant(), Optional.of(refs.get(0)));
            }
            return refused(new TenantDecision.Refuse(ErrorCode.FIELD_INVALID, null, "subject-ref"));
        }
        meters.counter("gateway.subjectref.dropped").increment();
        return new Admit(pass.tenant(), Optional.empty());
    }

    private TenantDecision.Refuse refused(TenantDecision.Refuse refuse) {
        meters.counter("gateway.tenant.refused", "reason", refuse.reason()).increment();
        return refuse;
    }
}
