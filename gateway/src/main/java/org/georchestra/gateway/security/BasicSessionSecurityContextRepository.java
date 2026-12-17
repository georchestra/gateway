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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import org.georchestra.gateway.security.ldap.extended.GeorchestraUserNamePasswordAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.server.context.ServerSecurityContextRepository;
import org.springframework.security.web.server.context.WebSessionServerSecurityContextRepository;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebSession;

import reactor.core.publisher.Mono;

/**
 * Store the context and its verification metadata together as one session
 * attribute.
 */
final class BasicSessionSecurityContextRepository implements ServerSecurityContextRepository {
    static final String BASIC = "GEORCHESTRA_BASIC_SECURITY_CONTEXT";
    static final String STANDARD = WebSessionServerSecurityContextRepository.DEFAULT_SPRING_SECURITY_CONTEXT_ATTR_NAME;
    static final String LEGACY = SessionAwareBasicAuthentication.class.getName() + ".verifiedAt";
    static final String LOGOUT = BASIC + ".logout";
    static final String RESULT = BASIC + ".result";
    private final Duration interval;
    private final Clock clock;

    BasicSessionSecurityContextRepository(Duration interval, Clock clock) {
        if (interval == null || interval.isNegative() || interval.isZero()) {
            throw new IllegalArgumentException("Basic session reauthentication interval must be positive");
        }
        this.interval = interval;
        this.clock = clock;
    }

    // Before Spring loads its standard context, discard only positively identified
    // PR 311 sessions.
    static void clean(WebSession session, boolean enabled) {
        var attributes = session.getAttributes();
        if (attributes.containsKey(LEGACY) || attributes.containsKey(LEGACY + ".login")
                || attributes.containsKey(LEGACY + ".identity")) {
            SecurityContext context = session.getAttribute(STANDARD);
            if (context != null && isBasic(context.getAuthentication())
                    && !Boolean.TRUE.equals(attributes.get(LEGACY + ".form"))) {
                attributes.remove(STANDARD);
            }
            attributes.remove(LEGACY);
            attributes.remove(LEGACY + ".login");
            attributes.remove(LEGACY + ".identity");
        }
        if ((!enabled || attributes.containsKey(STANDARD)) && attributes.containsKey(BASIC)) {
            attributes.remove(BASIC);
        }
    }

    record Verified(Authentication authentication, long at, String login) {
    }

    Verified read(WebSession session) {
        if (session.getAttributes().containsKey(STANDARD)) {
            return null;
        }
        Object value = session.getAttribute(BASIC);
        if (value instanceof Map<?, ?> data && data.get("context") instanceof SecurityContext context
                && isBasic(context.getAuthentication()) && data.get("login") instanceof String login) {
            long at = data.get("verifiedAt") instanceof Number time ? time.longValue() : Long.MIN_VALUE;
            return new Verified(context.getAuthentication(), at, login);
        }
        return null;
    }

    boolean fresh(Verified stored) {
        if (stored == null || stored.at() == Long.MIN_VALUE) {
            return false;
        }
        Instant verified = Instant.ofEpochMilli(stored.at());
        Instant now = clock.instant();
        return !verified.isAfter(now) && Duration.between(verified, now).compareTo(interval) < 0;
    }

    @Override
    public Mono<SecurityContext> load(ServerWebExchange exchange) {
        return exchange.getSession().mapNotNull(this::read).filter(this::fresh)
                .map(stored -> new SecurityContextImpl(stored.authentication()));
    }

    @Override
    public Mono<Void> save(ServerWebExchange exchange, SecurityContext context) {
        return exchange.getSession().flatMap(session -> {
            var attributes = session.getAttributes();
            if (context == null || Boolean.TRUE.equals(exchange.getAttribute(LOGOUT))) {
                attributes.remove(BASIC);
                return Mono.empty();
            }
            if (attributes.containsKey(STANDARD)) {
                return Mono.empty();
            }
            Verified previous = read(session);
            Authentication current = context.getAuthentication();
            if (previous != null && !identity(previous.authentication()).equals(identity(current))) {
                return Mono.empty();
            }
            Verified verified = exchange.getAttribute(RESULT);
            if (verified == null) {
                return Mono.empty(); // No write on reuse, including concurrent renewals.
            }
            if (verified.authentication() != current || !isBasic(current)) {
                return Mono.error(new IllegalStateException("Unexpected Basic authentication result"));
            }
            Map<String, Object> snapshot = new HashMap<>();
            snapshot.put("context", context);
            snapshot.put("verifiedAt", verified.at());
            snapshot.put("login", verified.login());
            attributes.put(BASIC, snapshot);
            return previous == null ? session.changeSessionId() : Mono.empty();
        });
    }

    static boolean isBasic(Authentication authentication) {
        return authentication != null && authentication.isAuthenticated()
                && (authentication instanceof UsernamePasswordAuthenticationToken
                        || authentication instanceof GeorchestraUserNamePasswordAuthenticationToken);
    }

    private static String identity(Authentication authentication) {
        String provider = authentication instanceof GeorchestraUserNamePasswordAuthenticationToken ldap
                ? ldap.getConfigName() : "";
        return provider + ":" + authentication.getName();
    }
}
