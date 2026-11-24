package {{root}}.core.adapter.in.web;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebExceptionHandler;

import {{root}}.core.security.SecurityErrorWriter;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * The last stop for an error raised outside every handler, in a filter (GUIDE §8, decided: D1, D17).
 * Ahead of Boot's default handler, which answers with its own body and logs the full request URI,
 * query string included. Here: the envelope, and a log line with the path only; the stack trace
 * is printed without its message (MessageFreeThrowableConverter).
 */
@Component
@Order(-2)
@RequiredArgsConstructor
@Slf4j
public class LastResortErrorHandler implements WebExceptionHandler {

    private final SecurityErrorWriter writer;

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable ex) {
        if (exchange.getResponse().isCommitted()) {
            return Mono.error(ex);
        }
        String path = exchange.getRequest().getPath().value();
        if (ex instanceof AppException appException) {
            int status = appException.getHttpStatus();
            if (status >= 500) {
                log.error("Application error at {}: {} {}", path, status, appException.getErrorCode().name());
            } else {
                log.warn("Application error at {}: {} {}", path, status, appException.getErrorCode().name());
            }
            return writer.respond(exchange, appException.getErrorCode());
        }
        if (ex instanceof ResponseStatusException statusException) {
            int status = statusException.getStatusCode().value();
            log.warn("Request refused at {}: {}", path, status);
            return writer.respondStatus(exchange, status);
        }
        log.error("Unhandled error outside a handler at {}: {}", path, ex.getClass().getSimpleName(), ex);
        return writer.respond(exchange, ErrorCode.INTERNAL_ERROR);
    }
}
