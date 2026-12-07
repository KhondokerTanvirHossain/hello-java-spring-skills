package com.elioo.gateway.route;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.web.server.firewall.ServerExchangeRejectedHandler;

import com.elioo.gateway.core.security.SecurityErrorWriter;
import com.elioo.gateway.core.validation.ErrorCode;
import com.elioo.gateway.edge.GatewayAttributes;

import lombok.extern.slf4j.Slf4j;

/**
 * Spring Security's strict firewall refuses a path with an encoded slash, a dot segment, a matrix
 * parameter or a backslash with a plain 400, outside the envelope. The firewall stays fully on, and
 * only its answer changes: a request no route owns (the route table has already refused such a path,
 * as it refuses it for every route) is {@code HTTP_404} like any other; one the table did route, and
 * the firewall refused for another reason (a header, a parameter), is {@code REQUEST_INVALID}.
 */
@Configuration
@Slf4j
public class FirewallRejectionConfig {

    @Bean
    public ServerExchangeRejectedHandler serverExchangeRejectedHandler(SecurityErrorWriter writer) {
        return (exchange, rejection) -> {
            if (exchange.getAttribute(GatewayAttributes.ROUTE_TARGET) == null) {
                log.warn("Request refused at {}: 404", exchange.getRequest().getPath().value());
                return writer.respondStatus(exchange, 404);
            }
            log.warn("Request refused by the firewall at {}", exchange.getRequest().getPath().value());
            return writer.write(exchange, ErrorCode.REQUEST_INVALID);
        };
    }
}
