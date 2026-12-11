package com.elioo.appointment.core.logging;

import java.util.List;

import org.slf4j.MDC;
import org.springframework.context.annotation.Configuration;

import com.elioo.appointment.core.filters.MDCKeys;
import com.elioo.appointment.core.security.TenantContext;

import io.micrometer.context.ContextRegistry;
import io.micrometer.context.ThreadLocalAccessor;

/**
 * Puts the request's own MDC keys on every log line, on every thread (GUIDE §7, decided: D18).
 *
 * <p>The request filters write {@code Trace-Id}, {@code client-request-id}, {@code Method},
 * {@code Uri} and {@code userId} into the Reactor context. With {@code spring.reactor.context-propagation=auto}, Reactor restores
 * the accessors registered here around every signal, on whichever thread runs it, and puts the
 * previous values back afterwards: nothing leaks to the next request. Micrometer Tracing does the
 * same for {@code traceId} and {@code spanId}. The tenant bound by the tenant admission ({@code TenantContext}) travels the same way, and
 * {@code tenantId} (P51) is one more MDC key. This replaces the old {@code HooksConfig}.
 */
@Configuration
public class ContextPropagationConfig {

    static final List<String> PROPAGATED_KEYS =
            List.of(MDCKeys.REQUEST_TRACE_ID, MDCKeys.CLIENT_REQUEST_ID, MDCKeys.METHOD, MDCKeys.URI, MDCKeys.USER_ID,
                    MDCKeys.TENANT_ID);

    public ContextPropagationConfig() {
        ContextRegistry registry = ContextRegistry.getInstance();
        PROPAGATED_KEYS.forEach(key -> registry.registerThreadLocalAccessor(new MdcAccessor(key)));
        registry.registerThreadLocalAccessor(TenantContext.accessor());
    }

    /** One MDC key, read from and written to the Reactor context under the same name. */
    static final class MdcAccessor implements ThreadLocalAccessor<String> {

        private final String key;

        MdcAccessor(String key) {
            this.key = key;
        }

        @Override
        public Object key() {
            return key;
        }

        @Override
        public String getValue() {
            return MDC.get(key);
        }

        @Override
        public void setValue(String value) {
            MDC.put(key, value);
        }

        @Override
        public void setValue() {
            MDC.remove(key);
        }
    }
}
