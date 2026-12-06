package com.elioo.gateway.trace;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.reactive.HttpHandlerDecoratorFactory;

import com.elioo.gateway.core.filters.IWebFilter;

/**
 * The access line's last resort: the filter cannot see what the exception handlers do after it, nor a
 * request they never answer because the client left. This wraps the whole HTTP handler, so whatever
 * happened, the line is written when the request is over, once ({@link IWebFilter#finish}).
 */
@Configuration
public class AccessLineLastResort {

    @Bean
    public HttpHandlerDecoratorFactory accessLineDecorator(IWebFilter accessLine) {
        return handler -> (request, response) ->
                handler.handle(request, response).doFinally(signal -> accessLine.finish(response));
    }
}
