package com.mercadoinventos.gateway;

import java.time.Duration;
import org.springframework.cloud.gateway.config.HttpClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Cuánto recuerda el gateway la IP de cada servicio.
 *
 * <p>Reactor Netty (el cliente HTTP del gateway) no usa el resolver de la JVM: trae el suyo y respeta
 * el TTL que devuelve el DNS. El DNS interno de Docker responde con TTL de 600 s, así que si recreas
 * un servicio (rebuild, {@code docker compose up} con cambios) y el contenedor nuevo recibe otra IP,
 * el gateway sigue llamando a la vieja durante ~10 minutos: "Connection refused" → 500.
 *
 * <p>Es el mismo problema que el {@code resolver} de nginx (lab 16): en ambos casos se acorta
 * la caché. En Kubernetes el nombre de un Service apunta a una IP estable, así que allí no se nota.
 * Se descubrió en el lab 22, al juntar todo.
 */
@Configuration
class UpstreamDnsConfig {

    static final Duration MAX_DNS_CACHE = Duration.ofSeconds(10);

    @Bean
    HttpClientCustomizer shortDnsCache() {
        return client -> client.resolver(spec -> spec.cacheMaxTimeToLive(MAX_DNS_CACHE));
    }
}
