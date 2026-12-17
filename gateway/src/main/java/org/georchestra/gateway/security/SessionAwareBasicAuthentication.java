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

import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.web.server.authentication.HttpBasicServerAuthenticationEntryPoint;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Install the Basic session filters around Spring Security's HTTP Basic filter.
 */
final class SessionAwareBasicAuthentication {
    private static final String REQUIRED = SessionAwareBasicAuthentication.class.getName() + ".required";

    private SessionAwareBasicAuthentication() {
    }

    static void configure(ServerHttpSecurity http, ReactiveAuthenticationManager manager, Duration interval) {
        boolean enabled = interval != null;
        http.addFilterBefore((exchange, chain) -> exchange.getSession().flatMap(session -> {
            BasicSessionSecurityContextRepository.clean(session, enabled);
            return chain.filter(exchange);
        }), SecurityWebFiltersOrder.REACTOR_CONTEXT);
        if (!enabled) {
            return;
        }
        Clock clock = Clock.systemUTC();
        var repository = new BasicSessionSecurityContextRepository(interval, clock);
        var authenticationManager = new BasicSessionAuthenticationManager(manager, repository, clock);
        var entryPoint = new HttpBasicServerAuthenticationEntryPoint();
        http.httpBasic(
                basic -> basic.authenticationManager(authenticationManager).securityContextRepository(repository));
        http.addFilterBefore((exchange, chain) -> exchange.getSession().flatMap(session -> {
            if (HttpMethod.GET.equals(exchange.getRequest().getMethod())
                    && "/logout".equals(exchange.getRequest().getPath().pathWithinApplication().value())) {
                exchange.getAttributes().put(BasicSessionSecurityContextRepository.LOGOUT, true);
                session.getAttributes().remove(BasicSessionSecurityContextRepository.BASIC);
                return chain.filter(exchange);
            }
            if (!session.getAttributes().containsKey(BasicSessionSecurityContextRepository.BASIC)) {
                return chain.filter(exchange);
            }
            return repository.load(exchange).map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                    .flatMap(context -> {
                        if (context.isPresent()) {
                            return chain.filter(exchange).contextWrite(
                                    ReactiveSecurityContextHolder.withSecurityContext(Mono.just(context.get())));
                        }
                        exchange.getAttributes().put(REQUIRED, true);
                        return chain.filter(exchange).contextWrite(ReactiveSecurityContextHolder.clearContext());
                    });
        }).contextWrite(context -> context.put(BasicSessionAuthenticationManager.EXCHANGE_KEY, exchange)),
                SecurityWebFiltersOrder.HTTP_BASIC);

        // A converter may return empty. Require a positive result even on public
        // routes.
        http.addFilterAfter((exchange, chain) -> {
            if (Boolean.TRUE.equals(exchange.getAttribute(REQUIRED))
                    && !Boolean.TRUE.equals(exchange.getAttribute(BasicSessionAuthenticationManager.ACCEPTED))) {
                return entryPoint.commence(exchange,
                        new InsufficientAuthenticationException("Basic session requires reauthentication"));
            }
            return chain.filter(exchange);
        }, SecurityWebFiltersOrder.HTTP_BASIC);
        // Profile resolution in the existing gateway may still perform blocking LDAP
        // reads.
        http.addFilterAfter(
                (exchange,
                        chain) -> ReactiveSecurityContextHolder.getContext().map(SecurityContext::getAuthentication)
                                .filter(BasicSessionSecurityContextRepository::isBasic).hasElement()
                                .flatMap(basic -> basic ? Mono.defer(() -> chain.filter(exchange))
                                        .subscribeOn(Schedulers.boundedElastic()) : chain.filter(exchange)),
                SecurityWebFiltersOrder.ANONYMOUS_AUTHENTICATION);
    }
}
