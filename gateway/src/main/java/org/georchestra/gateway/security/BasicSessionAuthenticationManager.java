/*
 * Copyright (C) 2026 by the geOrchestra PSC
 *
 * This file is part of geOrchestra.
 *
 * geOrchestra is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option)
 * any later version.
 *
 * geOrchestra is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for
 * more details.
 *
 * You should have received a copy of the GNU General Public License along with
 * geOrchestra. If not, see <http://www.gnu.org/licenses/>.
 */
package org.georchestra.gateway.security;

import static org.georchestra.gateway.security.SessionAwareBasicAuthentication.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.CredentialsContainer;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebSession;

import reactor.core.publisher.Mono;

/** Share concurrent LDAP renewals within a gateway instance. */
final class BasicSessionAuthenticationManager implements ReactiveAuthenticationManager {
    static final Object EXCHANGE_KEY = new Object();
    private final SessionAwareBasicAuthentication sessions;
    private final ReactiveAuthenticationManager delegate;
    private final Clock clock;
    private final ConcurrentHashMap<String, Mono<Verified>> inFlight = new ConcurrentHashMap<>();
    private final byte[] digestSalt = new byte[32];

    BasicSessionAuthenticationManager(ReactiveAuthenticationManager delegate,
            SessionAwareBasicAuthentication sessions, Clock clock) {
        this.sessions = sessions;
        this.delegate = delegate;
        this.clock = clock;
        new SecureRandom().nextBytes(digestSalt);
    }

    @Override
    public Mono<Authentication> authenticate(Authentication token) {
        return Mono.deferContextual(context -> {
            ServerWebExchange exchange = context.get(EXCHANGE_KEY);
            return exchange.getSession()
                    .flatMap(session -> ReactiveSecurityContextHolder.getContext()
                            .flatMap(securityContext -> Mono.justOrEmpty(securityContext.getAuthentication()))
                            .map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty()).flatMap(current -> {
                                Authentication existing = latest(session, current.orElse(null));
                                String login = session.getAttribute(LOGIN_NAME);
                                if (isBasic(existing) && token.getName().equals(login) && sessions.fresh(session, existing)) {
                                    return Mono.just(existing);
                                }
                                return verify(exchange, session, token, existing);
                            }));
        });
    }

    Mono<Authentication> verify(ServerWebExchange exchange, WebSession session, Authentication token,
            Authentication existing) {
        // A failed request must only invalidate the Basic session whose login
        // is being renewed. In particular, preserve form and OIDC sessions,
        // and do not invalidate Alice's session when Bob supplies credentials.
        boolean renewing = isBasic(existing) && !Boolean.TRUE.equals(session.getAttribute(FORM_SESSION))
                && token.getName().equals(session.getAttribute(LOGIN_NAME)) && !sessions.fresh(session, existing);
        Mono<Verified> operation;
        if (renewing) {
            // Coalesce only concurrent renewals of this session AND these credentials.
            // The salted digest is never logged. Entries disappear when verification ends.
            String key = session.getId() + ":" + credentialDigest(token);
            operation = inFlight.computeIfAbsent(key,
                    ignored -> performVerification(token).doFinally(signal -> inFlight.remove(key)).cache());
        } else {
            operation = performVerification(token);
        }
        return operation.doOnNext(result -> exchange.getAttributes().put(FRESH_RESULT_AT, result))
                .map(Verified::authentication).onErrorResume(AuthenticationException.class,
                        error -> renewing ? session.invalidate().then(Mono.error(error)) : Mono.error(error));
    }

    private Mono<Verified> performVerification(Authentication token) {
        return Mono.defer(() -> delegate.authenticate(token)).map(authentication -> {
            erase(authentication);
            return new Verified(authentication, clock.instant().toEpochMilli(), token.getName());
        });
    }

    private String credentialDigest(Authentication token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(digestSalt);
            digest.update(token.getName().getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(Objects.toString(token.getCredentials(), "").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void erase(Authentication authentication) {
        if (authentication instanceof CredentialsContainer credentials) {
            credentials.eraseCredentials();
        }
    }

    record Verified(Authentication authentication, long at, String login) {
    }
}