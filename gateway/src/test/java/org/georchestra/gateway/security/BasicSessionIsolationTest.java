package org.georchestra.gateway.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.web.server.WebSession;

import reactor.core.publisher.Mono;

class BasicSessionIsolationTest {
    private static final String CONTEXT = BasicSessionSecurityContextRepository.STANDARD;
    private static final String BASIC = BasicSessionSecurityContextRepository.BASIC;
    private final MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/wms"));
    private final WebSession session = exchange.getSession().block();
    private final BasicSessionSecurityContextRepository repository = new BasicSessionSecurityContextRepository(
            Duration.ofHours(1), Clock.systemUTC());
    private final BasicSessionAuthenticationManager basic = new BasicSessionAuthenticationManager(
            token -> Mono.error(new BadCredentialsException("rejected")), repository, Clock.systemUTC());

    private Authentication user(String name) {
        return UsernamePasswordAuthenticationToken.authenticated(name, null,
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    private Authentication oidc() {
        var principal = new DefaultOAuth2User(List.of(new SimpleGrantedAuthority("ROLE_USER")), Map.of("sub", "alice"),
                "sub");
        return new OAuth2AuthenticationToken(principal, principal.getAuthorities(), "keycloak");
    }

    private void seed(Authentication authentication, boolean form) {
        session.start();
        if (form || authentication instanceof OAuth2AuthenticationToken) {
            session.getAttributes().put(CONTEXT, new SecurityContextImpl(authentication));
        } else {
            session.getAttributes().put(BASIC, new HashMap<>(Map.of("context", new SecurityContextImpl(authentication),
                    "login", authentication.getName(), "verifiedAt", 0L)));
        }
    }

    private void assertPreservedOnSuccess(Authentication existing, boolean form, String basicName) {
        seed(existing, form);
        String id = session.getId();
        var before = new HashMap<>(session.getAttributes());
        Authentication technical = user(basicName);
        verified(technical);
        repository.save(exchange, new SecurityContextImpl(technical)).block();
        assertThat(session.getId()).isEqualTo(id);
        assertThat(session.getAttributes()).isEqualTo(before);
        assertThat(session.isExpired()).isFalse();
    }

    @Test
    void successfulTechnicalBasicDoesNotReplaceOidcOrRotateItsSession() {
        assertPreservedOnSuccess(oidc(), false, "geoserver_privileged_user");
    }

    @Test
    void successfulBasicWithSameNameDoesNotReplaceFormSession() {
        assertPreservedOnSuccess(user("alice"), true, "alice");
    }

    @Test
    void successfulOtherBasicIdentityDoesNotReplaceExistingBasicSession() {
        assertPreservedOnSuccess(user("alice"), false, "bob");
    }

    private void failedVerification(Authentication existing, boolean form, String requested, boolean invalidates) {
        seed(existing, form);
        Mono<Authentication> result = basic.verify(exchange, session,
                UsernamePasswordAuthenticationToken.unauthenticated(requested, "wrong"));
        assertThatThrownBy(result::block).isInstanceOf(BadCredentialsException.class);
        assertThat(session.isExpired()).isEqualTo(invalidates);
    }

    @Test
    void failedOtherBasicIdentityDoesNotInvalidateExistingSession() {
        failedVerification(user("alice"), false, "bob", false);
    }

    @Test
    void failedBasicWithSameNameDoesNotInvalidateFormSession() {
        failedVerification(user("alice"), true, "alice", false);
    }

    @Test
    void failedBasicDoesNotInvalidateOidcSession() {
        failedVerification(oidc(), false, "alice", false);
    }

    @Test
    void failedRenewalOfOwnBasicSessionStillInvalidatesIt() {
        failedVerification(user("alice"), false, "alice", true);
    }

    private void verified(Authentication authentication) {
        exchange.getAttributes().put(BasicSessionSecurityContextRepository.RESULT,
                new BasicSessionSecurityContextRepository.Verified(authentication, System.currentTimeMillis(),
                        authentication.getName()));
    }

    @Test
    void disablingRemovesBasicOnly() {
        seed(user("alice"), false);
        BasicSessionSecurityContextRepository.clean(session, false);
        assertThat(session.getAttributes()).doesNotContainKeys(BASIC, CONTEXT);
    }

    @Test
    void legacyCleanupPreservesBrowserSessions() {
        for (boolean enabled : List.of(true, false)) {
            seed(user("alice"), true);
            BasicSessionSecurityContextRepository.clean(session, enabled);
            assertThat(session.getAttributes()).containsKey(CONTEXT);
            session.getAttributes().put(BasicSessionSecurityContextRepository.LEGACY, 1L);
            BasicSessionSecurityContextRepository.clean(session, enabled);
            assertThat(session.getAttributes()).doesNotContainKey(CONTEXT);
            seed(oidc(), false);
            session.getAttributes().put(BasicSessionSecurityContextRepository.LEGACY, 1L);
            BasicSessionSecurityContextRepository.clean(session, enabled);
            assertThat(session.getAttributes()).containsKey(CONTEXT);
        }
    }

    @Test
    void newBasicLoginStillPersistsAndRotatesSessionId() {
        session.start();
        String oldId = session.getId();
        Authentication alice = user("alice");
        verified(alice);
        repository.save(exchange, new SecurityContextImpl(alice)).block();
        assertThat(session.getId()).isNotEqualTo(oldId);
        assertThat(repository.read(session).login()).isEqualTo("alice");
        assertThat(session.getAttributes()).doesNotContainKey(CONTEXT);
        assertThat(repository.read(session).authentication()).isSameAs(alice);
    }

    @Test
    void ownBasicRenewalStillReplacesAuthenticationWithoutRotation() {
        seed(user("alice"), false);
        String id = session.getId();
        Authentication renewed = user("alice");
        verified(renewed);
        repository.save(exchange, new SecurityContextImpl(renewed)).block();
        assertThat(session.getId()).isEqualTo(id);
        assertThat(session.getAttributes()).doesNotContainKey(CONTEXT);
        assertThat(repository.read(session).authentication()).isSameAs(renewed);
        assertThat(repository.read(session).login()).isEqualTo("alice");
    }
}
