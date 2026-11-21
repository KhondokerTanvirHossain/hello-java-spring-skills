package {{root}}.core.security;

import java.util.List;

import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;
import org.springframework.security.web.server.authentication.ServerAuthenticationConverter;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;

/** trust-gateway mode only: the identity header becomes the authenticated caller. */
public class TrustGatewayAuthenticationConverter implements ServerAuthenticationConverter {

    private final String identityHeader;

    public TrustGatewayAuthenticationConverter(String identityHeader) {
        this.identityHeader = identityHeader;
    }

    @Override
    public Mono<Authentication> convert(ServerWebExchange exchange) {
        String identity = exchange.getRequest().getHeaders().getFirst(identityHeader);
        if (identity == null || identity.isBlank()) {
            return Mono.empty();
        }
        return Mono.just(new PreAuthenticatedAuthenticationToken(identity, "n/a", List.of()));
    }
}
