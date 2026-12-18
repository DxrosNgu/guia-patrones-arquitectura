package com.mercadoinventos.gateway;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * IDENTIDAD PROPAGADA: el gateway ya validó el token, así que le dice a los servicios de atrás QUIÉN es el
 * usuario con un header simple, X-User. El historial (CQRS) confía en él y no valida tokens.
 *
 * <p>Lo primero es BORRAR el X-User que llegue de afuera: si no, cualquiera podría mandar
 * "X-User: ana" y leer los pedidos de ana. Por eso, también, un servicio que confía en X-User nunca debe
 * ser alcanzable sin pasar por aquí.
 */
@Component
public class IdentityHeaderFilter implements GlobalFilter, Ordered {

    static final String HEADER = "X-User";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        return ReactiveSecurityContextHolder.getContext()
            .map(SecurityContext::getAuthentication)
            .filter(Authentication::isAuthenticated)
            .map(Authentication::getName)                  // preferred_username (ver SecurityConfig)
            .map(user -> withUser(exchange, user))
            .defaultIfEmpty(withUser(exchange, null))
            .flatMap(chain::filter);
    }

    private static ServerWebExchange withUser(ServerWebExchange exchange, String user) {
        return exchange.mutate().request(request -> request.headers(headers -> {
            headers.remove(HEADER);
            if (user != null) {
                headers.set(HEADER, user);
            }
        })).build();
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
