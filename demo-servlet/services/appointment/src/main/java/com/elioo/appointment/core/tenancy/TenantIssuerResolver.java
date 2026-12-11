package com.elioo.appointment.core.tenancy;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationManagerResolver;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoderFactory;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider;
import org.springframework.security.oauth2.server.resource.authentication.JwtIssuerAuthenticationManagerResolver;

import com.elioo.appointment.core.security.CodedAuthenticationException;
import com.elioo.appointment.core.validation.ErrorCode;

/**
 * Verifies each token against the keys of its own issuer (P51, R3): the issuer is read from the token, then asked of
 * {@link TenantIssuers}. A trusted issuer gets a manager, built once, whose decoder comes from the
 * {@link JwtDecoderFactory} and whose result is the kit's own authentication (the roles, the tenant claims). A
 * pending issuer (a realm no directory record names yet) gets a manager that refuses with {@code TENANT_NOT_READY}
 * without any decoder having been built, so a caller cannot make the service fetch keys from an address it has not
 * been told about. Any other issuer is an invalid issuer: 401.
 */
public final class TenantIssuerResolver implements AuthenticationManagerResolver<HttpServletRequest> {

    private static final AuthenticationManager NOT_READY = authentication -> {
        throw new CodedAuthenticationException(ErrorCode.TENANT_NOT_READY);
    };

    private final Map<String, AuthenticationManager> managers = new ConcurrentHashMap<>();
    private final JwtIssuerAuthenticationManagerResolver delegate;

    public TenantIssuerResolver(TenantIssuers issuers, JwtDecoderFactory<String> decoders,
            Converter<Jwt, AbstractAuthenticationToken> toAuthentication) {
        this.delegate = new JwtIssuerAuthenticationManagerResolver(issuer -> {
            if (issuers.trusted(issuer)) {
                return managerOf(issuer, decoders, toAuthentication);
            }
            return issuers.pending(issuer) ? NOT_READY : null;
        });
    }

    /**
     * The manager of a trusted issuer, built on first use. Building a decoder may fetch the issuer's keys (Nimbus
     * discovers the issuer when the servlet decoder is built), so it happens outside the map's lock, and a failure is
     * ours to answer (503, a service error) and is not kept: the next request tries again.
     */
    private AuthenticationManager managerOf(String issuer, JwtDecoderFactory<String> decoders,
            Converter<Jwt, AbstractAuthenticationToken> toAuthentication) {
        AuthenticationManager known = managers.get(issuer);
        if (known != null) {
            return known;
        }
        JwtDecoder decoder;
        try {
            decoder = decoders.createDecoder(issuer);
        } catch (RuntimeException e) {
            throw new AuthenticationServiceException("The issuer cannot be reached", e);
        }
        return managers.computeIfAbsent(issuer, trusted -> manager(decoder, toAuthentication));
    }

    @Override
    public AuthenticationManager resolve(HttpServletRequest request) {
        return delegate.resolve(request);
    }

    private static AuthenticationManager manager(JwtDecoder decoder,
            Converter<Jwt, AbstractAuthenticationToken> toAuthentication) {
        JwtAuthenticationProvider provider = new JwtAuthenticationProvider(unreachableIsServiceError(decoder));
        provider.setJwtAuthenticationConverter(toAuthentication);
        return provider::authenticate;
    }

    /**
     * An issuer whose keys cannot be fetched is ours to answer (503), not a 500 and not a 401 that sends a client
     * into a re-login loop: as a {@link JwtException} Spring's provider makes it an authentication service error.
     */
    private static JwtDecoder unreachableIsServiceError(JwtDecoder decoder) {
        return token -> {
            try {
                return decoder.decode(token);
            } catch (JwtException e) {
                throw e;
            } catch (RuntimeException e) {
                throw new JwtException("The issuer cannot be reached", e);
            }
        };
    }
}
