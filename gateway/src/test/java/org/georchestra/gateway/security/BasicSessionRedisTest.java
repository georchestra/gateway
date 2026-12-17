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

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.georchestra.gateway.session.redis.RedisSessionConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

import reactor.core.publisher.Mono;

/** Run against a disposable Redis or Valkey on localhost. */
@EnabledIfEnvironmentVariable(named = "GATEWAY_TEST_REDIS_PORT", matches = "[0-9]+")
class BasicSessionRedisTest {

    @Configuration
    @EnableWebFlux
    @EnableWebFluxSecurity
    static class Node {
        final AtomicInteger checks = new AtomicInteger();
        volatile boolean admin = true;
        volatile boolean disabled;
        @org.springframework.beans.factory.annotation.Value("${test.interval}")
        String duration;

        @Bean
        SecurityWebFilterChain chain(ServerHttpSecurity http) {
            http.authorizeExchange(rules -> rules.anyExchange().permitAll());
            SessionAwareBasicAuthentication.configure(http, token -> {
                checks.incrementAndGet();
                if (disabled) {
                    return Mono.error(new org.springframework.security.authentication.DisabledException("Disabled"));
                }
                return Mono.just(UsernamePasswordAuthenticationToken.authenticated(token.getName(), null,
                        List.of(new SimpleGrantedAuthority(admin ? "ROLE_ADMIN" : "ROLE_USER"))));
            }, duration.isEmpty() ? null : Duration.parse(duration));
            return http.build();
        }

        @Bean
        RouterFunction<ServerResponse> routes() {
            return RouterFunctions.route()
                    .GET("/role",
                            request -> request.principal().cast(org.springframework.security.core.Authentication.class)
                                    .map(auth -> auth.getAuthorities().iterator().next().getAuthority())
                                    .defaultIfEmpty("anonymous").flatMap(role -> ServerResponse.ok().bodyValue(role)))
                    .build();
        }
    }

    private AnnotationConfigApplicationContext node(Duration interval) {
        var context = new AnnotationConfigApplicationContext();
        TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context,
                "test.interval=" + (interval == null ? "" : interval), "spring.session.redis.host=127.0.0.1",
                "spring.session.redis.password=",
                "spring.session.redis.port=" + System.getenv("GATEWAY_TEST_REDIS_PORT"));
        context.register(RedisSessionConfiguration.class, Node.class);
        context.getBeanFactory()
                .setConversionService(new org.springframework.boot.convert.ApplicationConversionService());
        context.refresh();
        return context;
    }

    private String login(WebTestClient client) {
        return client.get().uri("/role").headers(h -> h.setBasicAuth("alice", "test")).exchange().expectStatus().isOk()
                .expectBody(String.class).isEqualTo("ROLE_ADMIN").returnResult().getResponseCookies()
                .getFirst("SESSION").getValue();
    }

    private void renew(WebTestClient client, String id) {
        client.get().uri("/role").cookie("SESSION", id).headers(h -> h.setBasicAuth("alice", "test")).exchange()
                .expectStatus().isOk().expectBody(String.class).isEqualTo("ROLE_USER");
    }

    @Test
    void twoNodesShareSessionsAndRespectDisablement() {
        try (var a = node(Duration.ofMinutes(5)); var b = node(Duration.ofMinutes(5)); var off = node(null)) {
            var first = WebTestClient.bindToApplicationContext(a).build();
            var second = WebTestClient.bindToApplicationContext(b).build();
            var disabled = WebTestClient.bindToApplicationContext(off).build();
            String id = login(first);
            second.get().uri("/role").cookie("SESSION", id).exchange().expectStatus().isOk().expectBody(String.class)
                    .isEqualTo("ROLE_ADMIN");
            assertThat(b.getBean(Node.class).checks.get()).isZero();
            disabled.get().uri("/role").cookie("SESSION", id).exchange().expectStatus().isOk().expectBody(String.class)
                    .isEqualTo("anonymous");
            first.get().uri("/role").cookie("SESSION", id).exchange().expectStatus().isOk().expectBody(String.class)
                    .isEqualTo("anonymous");
        }
    }

    @Test
    void rejectedRenewalInvalidatesSessionOnBothNodes() {
        try (var a = node(Duration.ofMinutes(5)); var b = node(Duration.ofNanos(1))) {
            var first = WebTestClient.bindToApplicationContext(a).build();
            var second = WebTestClient.bindToApplicationContext(b).build();
            String id = login(first);
            b.getBean(Node.class).disabled = true;
            second.get().uri("/role").cookie("SESSION", id).headers(h -> h.setBasicAuth("alice", "test")).exchange()
                    .expectStatus().isUnauthorized();
            assertThat(b.getBean(Node.class).checks.get()).isEqualTo(1);
            first.get().uri("/role").cookie("SESSION", id).exchange().expectStatus().isOk().expectBody(String.class)
                    .isEqualTo("anonymous");
        }
    }

    @Test
    void concurrentRenewalsRefreshRolesAcrossNodes() throws InterruptedException {
        try (var a = node(Duration.ofSeconds(2)); var b = node(Duration.ofSeconds(2))) {
            var first = WebTestClient.bindToApplicationContext(a).build();
            var second = WebTestClient.bindToApplicationContext(b).build();
            String id = login(first);
            a.getBean(Node.class).admin = false;
            b.getBean(Node.class).admin = false;
            Thread.sleep(2100);
            second.get().uri("/role").cookie("SESSION", id).exchange().expectStatus().isUnauthorized();
            CompletableFuture.allOf(CompletableFuture.runAsync(() -> renew(first, id)),
                    CompletableFuture.runAsync(() -> renew(second, id))).join();
            for (var client : List.of(first, second)) {
                client.get().uri("/role").cookie("SESSION", id).exchange().expectStatus().isOk()
                        .expectBody(String.class).isEqualTo("ROLE_USER");
            }
        }
    }
}
