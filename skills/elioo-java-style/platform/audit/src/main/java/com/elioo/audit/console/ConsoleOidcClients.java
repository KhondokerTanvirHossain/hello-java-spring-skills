package com.elioo.audit.console;

import java.util.List;

import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.converter.FormHttpMessageConverter;
import org.springframework.security.oauth2.client.endpoint.OAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.endpoint.RestClientAuthorizationCodeTokenResponseClient;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenDecoderFactory;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenValidator;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoderFactory;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;

/**
 * The console's calls to the identity provider at sign-in (GUIDE §9 pool rule): the token response, the ID token's key
 * set and the userinfo all go through the kit's outbound pool ({@code core/config/HttpClientConfig}), so each is bounded
 * by {@code elioo.http-client.connect-timeout} and {@code response-timeout}, as every other outbound call. Spring
 * Security's own clients would not be: its userinfo {@code RestTemplate} has no timeout at all, and its token client has
 * no response timeout. Each is otherwise what Spring Security builds: the same converters, validators and error handler.
 *
 * <p>Discovery ({@link KeycloakRegistrations}) stays Spring Security's: its client has 30 s connect and read timeouts,
 * and it runs once per issuer.
 */
final class ConsoleOidcClients {

    private static final String MISSING_SIGNATURE_VERIFIER = "missing_signature_verifier";

    private ConsoleOidcClients() {
    }

    /**
     * The token response, from the kit's {@code RestClient.Builder} with the OAuth2 form and token-response converters.
     * An error status is the kit's {@code HttpClientErrorException}, its message the status, method and URI only;
     * Spring Security turns it into an {@code invalid_token_response}, and the sign-in fails as any other.
     */
    static OAuth2AccessTokenResponseClient<OAuth2AuthorizationCodeGrantRequest> tokenResponseClient(
            RestClient.Builder restClientBuilder) {
        RestClient restClient = restClientBuilder
                .configureMessageConverters(converters -> converters
                        .addCustomConverter(new FormHttpMessageConverter())
                        .addCustomConverter(new OAuth2AccessTokenResponseHttpMessageConverter()))
                .build();
        RestClientAuthorizationCodeTokenResponseClient client = new RestClientAuthorizationCodeTokenResponseClient();
        client.setRestClient(restClient);
        return client;
    }

    /** The userinfo call, on the kit's request factory, with Spring Security's OAuth2 error handler. */
    static DefaultOAuth2UserService userInfoService(ClientHttpRequestFactory requestFactory) {
        RestTemplate restTemplate = new RestTemplate(requestFactory);
        restTemplate.setErrorHandler(new OAuth2ErrorResponseErrorHandler());
        DefaultOAuth2UserService userInfo = new DefaultOAuth2UserService();
        userInfo.setRestOperations(restTemplate);
        return userInfo;
    }

    /** Spring Security's OIDC user service, its userinfo call made by {@link #userInfoService}. */
    static OidcUserService oidcUserService(DefaultOAuth2UserService userInfo) {
        OidcUserService oidcUsers = new OidcUserService();
        oidcUsers.setOauth2UserService(userInfo);
        return oidcUsers;
    }

    /**
     * The ID token's decoder, as {@link OidcIdTokenDecoderFactory} builds it for the default RS256 (the key set from the
     * registration's {@code jwk-set-uri}, the default validators with {@link OidcIdTokenValidator}, the default claim
     * types), with the key set fetched on the kit's request factory. A decoder per sign-in, as Spring Security's.
     */
    static JwtDecoderFactory<ClientRegistration> idTokenDecoders(ClientHttpRequestFactory requestFactory) {
        RestTemplate restTemplate = new RestTemplate(requestFactory);
        return registration -> {
            String jwkSetUri = registration.getProviderDetails().getJwkSetUri();
            if (!StringUtils.hasText(jwkSetUri)) {
                OAuth2Error error = new OAuth2Error(MISSING_SIGNATURE_VERIFIER,
                        "No jwk-set-uri for client registration '" + registration.getRegistrationId() + "'", null);
                throw new OAuth2AuthenticationException(error, error.toString());
            }
            NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(jwkSetUri)
                    .jwsAlgorithm(SignatureAlgorithm.RS256)
                    .restOperations(restTemplate)
                    .build();
            decoder.setJwtValidator(JwtValidators.createDefaultWithValidators(List.of(new OidcIdTokenValidator(registration))));
            decoder.setClaimSetConverter(OidcIdTokenDecoderFactory.createDefaultClaimTypeConverter());
            return decoder;
        };
    }
}
