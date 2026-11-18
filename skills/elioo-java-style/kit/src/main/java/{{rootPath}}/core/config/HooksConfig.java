package {{root}}.core.config;

import java.util.Map;
import java.util.Optional;

import org.reactivestreams.Subscription;
import org.slf4j.MDC;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Configuration;

import {{root}}.core.filters.MDCKeys;

import reactor.core.CoreSubscriber;
import reactor.core.publisher.Hooks;
import reactor.core.publisher.Operators;
import reactor.util.context.Context;

/**
 * Copies the MDC into Reactor operators (GUIDE §7).
 *
 * <p>{@code IWebFilter} puts the MDC map into the subscriber context; this hook puts it back
 * into the MDC when each operator is subscribed, so the trace id follows the request.
 */
@Configuration
public class HooksConfig {

    @SuppressWarnings("unchecked")
    public HooksConfig() {
        Hooks.onEachOperator(ApplicationContext.class.getName(),
            Operators.lift((scannable, coreSubscriber) -> new CoreSubscriber<Object>() {

                @Override
                public Context currentContext() {
                    return coreSubscriber.currentContext();
                }

                @Override
                public void onSubscribe(Subscription subscription) {
                    if (coreSubscriber.currentContext().hasKey(MDCKeys.CONTEXT_MAP)) {
                        Optional.ofNullable(coreSubscriber.currentContext().get(MDCKeys.CONTEXT_MAP))
                            .ifPresent(map -> MDC.setContextMap((Map<String, String>) map));
                    }
                    coreSubscriber.onSubscribe(subscription);
                }

                @Override
                public void onNext(Object value) {
                    coreSubscriber.onNext(value);
                }

                @Override
                public void onError(Throwable throwable) {
                    coreSubscriber.onError(throwable);
                }

                @Override
                public void onComplete() {
                    coreSubscriber.onComplete();
                }
            }));
    }
}
