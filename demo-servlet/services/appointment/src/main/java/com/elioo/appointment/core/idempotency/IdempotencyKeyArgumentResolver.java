package com.elioo.appointment.core.idempotency;

import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.core.MethodParameter;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.servlet.HandlerMapping;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.security.CallerArgumentResolver;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

/**
 * Gives a controller method its {@link IdempotencyKey} (P44): declare the parameter, then call
 * {@code key.withCommand(command)} once the body is read.
 *
 * <ul>
 *   <li>The key: the {@value IdempotencyKey#HEADER} header, checked by
 *       {@link IdempotencyKey#checkHeader}.</li>
 *   <li>The scope: the caller's {@code userId}, prefixed with its tenant when it has one
 *       ({@link IdempotencyKey#scopeOf}). No caller, or Spring's anonymous one, is
 *       {@code AUTH_REQUIRED}.</li>
 *   <li>The fingerprint's request line: the method, the route pattern the handler mapping matched, and
 *       the path variables it resolved.</li>
 * </ul>
 */
public class IdempotencyKeyArgumentResolver implements HandlerMethodArgumentResolver {

    private final RequestFingerprint fingerprints;

    public IdempotencyKeyArgumentResolver(RequestFingerprint fingerprints) {
        this.fingerprints = fingerprints;
    }

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return IdempotencyKey.class.equals(parameter.getParameterType());
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
                                  NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
        HttpServletRequest request = webRequest.getNativeRequest(HttpServletRequest.class);
        String key = IdempotencyKey.checkHeader(request.getHeader(IdempotencyKey.HEADER));
        Caller caller = CallerArgumentResolver.currentOrNull();
        if (caller == null) {
            throw new AppException(ErrorCode.AUTH_REQUIRED);
        }
        String pattern = (String) request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        @SuppressWarnings("unchecked")
        Map<String, String> pathVariables =
                (Map<String, String>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        return IdempotencyKey.of(IdempotencyKey.scopeOf(caller), key, request.getMethod(), pattern,
                pathVariables == null ? Map.of() : pathVariables, fingerprints);
    }
}
