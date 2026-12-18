package com.mercadoinventos.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * El gateway del lab 10 solo enruta: la observabilidad la pone el agente de OpenTelemetry, que aquí
 * no corre. Estos tests cuidan lo que sí es suyo: que cada ruta llegue a SU servicio y que el
 * traceparent que trae la petición no se pierda en el camino.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayRoutesTest {

    static final FakeService ORDERS = new FakeService("orders");
    static final FakeService INVENTORY = new FakeService("inventory");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("ORDERS_URL", ORDERS::url);
        registry.add("INVENTORY_URL", INVENTORY::url);
    }

    @Value("${local.server.port}")
    int port;

    WebTestClient client;

    @BeforeEach
    void setUp() {
        client = WebTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
        ORDERS.received.clear();
        INVENTORY.received.clear();
    }

    @Test
    void ordersGoToTheOrdersService() {
        client.get().uri("/api/orders").exchange()
            .expectStatus().isOk()
            .expectBody().jsonPath("$.service").isEqualTo("orders");
        client.post().uri("/api/orders").bodyValue("{}").exchange().expectStatus().isOk();

        assertThat(ORDERS.received).extracting(FakeService.Received::method, FakeService.Received::path)
            .containsExactly(
                tuple("GET", "/api/orders"),
                tuple("POST", "/api/orders"));
        assertThat(INVENTORY.received).isEmpty();
    }

    @Test
    void stockGoesToTheInventoryService() {
        client.get().uri("/api/stock/INV-001").exchange()
            .expectStatus().isOk()
            .expectBody().jsonPath("$.service").isEqualTo("inventory");

        assertThat(INVENTORY.received).extracting(FakeService.Received::path).containsExactly("/api/stock/INV-001");
        assertThat(ORDERS.received).isEmpty();
    }

    @Test
    void aPathWithoutARouteIs404AndReachesNoService() {
        client.get().uri("/api/catalog/inventions").exchange().expectStatus().isNotFound();

        assertThat(ORDERS.received).isEmpty();
        assertThat(INVENTORY.received).isEmpty();
    }

    @Test
    void theIncomingTraceparentReachesTheService() {
        // Sin el agente, el gateway lo reenvía tal cual. Con el agente (en compose), el agente crea el
        // span del gateway y reescribe el traceparent con el MISMO trace id y su propio span id.
        String traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

        client.get().uri("/api/stock/INV-001").header("traceparent", traceparent).exchange()
            .expectStatus().isOk();

        assertThat(INVENTORY.received).extracting(FakeService.Received::traceparent).containsExactly(traceparent);
    }

    @Test
    void healthIsUp() {
        client.get().uri("/actuator/health").exchange()
            .expectStatus().isOk()
            .expectBody().jsonPath("$.status").isEqualTo("UP");
    }
}
