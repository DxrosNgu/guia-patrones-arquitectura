package com.mercadoinventos.orders;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mercadoinventos.orders.saga.OutboxRelay;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.http.ContentType;
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata;
import io.smallrye.reactive.messaging.memory.InMemoryConnector;
import io.smallrye.reactive.messaging.memory.InMemorySink;
import jakarta.enterprise.inject.Any;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@QuarkusTest
@WithTestResource(InMemoryKafka.class)
@TestSecurity(user = "ana", roles = "buyer")
class OrchestratorTest {

    @Inject
    OrderSagaOrchestrator saga;

    @Inject
    OutboxRelay relay;

    @Inject
    @Any
    InMemoryConnector connector;

    final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void clean() {
        relay.publishPending();
        connector.sink("saga-out").clear();
    }

    // ── helpers ──────────────────────────────────────────────────────────

    static String placeOrder() {
        return given().contentType(ContentType.JSON)
            .body(Map.of("items", List.of(Map.of("sku", "INV-001", "quantity", 2))))
            .post("/api/orders").then().statusCode(202).extract().path("id");
    }

    static String reply(String type, String orderId) {
        return """
            {"eventId":"%s","type":"%s","aggregateId":"%s","occurredAt":"2026-11-16T10:00:00Z","payload":{"reason":"prueba"}}"""
            .formatted(UUID.randomUUID(), type, orderId);
    }

    void receive(String orderId, String... types) {
        for (String type : types) {
            saga.on(reply(type, orderId));
        }
    }

    /** Comandos enviados para ESTE pedido desde la última limpieza, como "Tipo→topic". */
    List<String> commands(String orderId) throws Exception {
        relay.publishPending();
        InMemorySink<String> sink = connector.sink("saga-out");
        List<String> out = new ArrayList<>();
        for (var message : sink.received()) {
            var command = json.readTree(message.getPayload());
            String topic = message.getMetadata(OutgoingKafkaRecordMetadata.class).orElseThrow().getTopic();
            if (!command.get("aggregateId").asText().equals(orderId) || topic.equals("orders.events")) {
                continue;   // los timeouts reenvían comandos de otros tests; los eventos de dominio van aparte
            }
            out.add(command.get("type").asText() + "→" + topic);
        }
        return out;
    }

    Map<String, Object> view(String id) {
        return given().get("/api/orders/" + id).then().statusCode(200).extract().as(Map.class);
    }

    String sagaState(String id) {
        return (String) view(id).get("sagaState");
    }

    void timeoutsAfter(Duration elapsed) {
        saga.checkTimeouts(Instant.now().plus(elapsed));
    }

    // ── camino feliz y fallas ────────────────────────────────────────────

    @Test
    void startsByAskingInventoryToReserve() throws Exception {
        String id = placeOrder();

        assertThat(sagaState(id)).isEqualTo("RESERVING_STOCK");
        assertThat(commands(id)).containsExactly("ReserveStock→inventory.commands");
    }

    @Test
    void happyPath() throws Exception {
        String id = placeOrder();

        receive(id, "StockReserved", "PaymentCompleted", "ShipmentScheduled");

        assertThat(commands(id)).containsExactly(
            "ReserveStock→inventory.commands", "ChargePayment→payments.commands", "ScheduleShipment→shipping.commands");
        assertThat(view(id)).containsEntry("status", "APPROVED").containsEntry("sagaState", "APPROVED");
    }

    @Test
    void noStockRejectsWithoutCompensating() throws Exception {
        String id = placeOrder();
        receive(id, "StockReservationFailed");

        assertThat(view(id)).containsEntry("status", "REJECTED");
        assertThat(commands(id)).containsExactly("ReserveStock→inventory.commands");
    }

    @Test
    void aDeclinedPaymentReleasesTheStock() throws Exception {
        String id = placeOrder();
        receive(id, "StockReserved", "PaymentFailed");

        assertThat(sagaState(id)).isEqualTo("COMPENSATING");
        assertThat(commands(id)).last().isEqualTo("ReleaseStock→inventory.commands");

        receive(id, "StockReleased");
        assertThat(view(id)).containsEntry("status", "REJECTED");
    }

    @Test
    void aFailedShipmentCompensatesBothStepsAndWaitsForBoth() throws Exception {
        String id = placeOrder();
        receive(id, "StockReserved", "PaymentCompleted", "ShipmentFailed");

        assertThat(commands(id)).contains("ReleaseStock→inventory.commands", "RefundPayment→payments.commands");
        receive(id, "StockReleased");
        assertThat(sagaState(id)).isEqualTo("COMPENSATING");   // falta el reembolso
        receive(id, "PaymentRefunded");
        assertThat(view(id)).containsEntry("status", "CANCELLED");
    }

    // ── timeouts (S6, S13) ───────────────────────────────────────────────

    @Test
    void aSlowPaymentIsAskedAgainNotCompensated() throws Exception {
        String id = placeOrder();
        receive(id, "StockReserved");
        commands(id);
        connector.sink("saga-out").clear();

        timeoutsAfter(Duration.ofSeconds(6));

        assertThat(commands(id)).containsExactly("ChargePayment→payments.commands");   // reconciliar
        assertThat(view(id)).containsEntry("attempts", 2);
        receive(id, "PaymentCompleted");
        assertThat(sagaState(id)).isEqualTo("SCHEDULING_SHIPMENT");
    }

    @Test
    void aParticipantThatNeverAnswersExpiresTheSagaAndCompensates() throws Exception {
        String id = placeOrder();
        receive(id, "StockReserved");

        for (int i = 1; i <= 3; i++) {
            timeoutsAfter(Duration.ofSeconds(6L * i));
        }

        assertThat(sagaState(id)).isEqualTo("COMPENSATING");
        assertThat(commands(id)).contains("ReleaseStock→inventory.commands", "RefundPayment→payments.commands");
        receive(id, "StockReleased", "PaymentRefunded");
        assertThat(view(id)).containsEntry("status", "EXPIRED");
    }

    @Test
    void afterThePivotATimeoutIsRetriedForever() throws Exception {
        String id = placeOrder();
        receive(id, "StockReserved", "PaymentCompleted");

        for (int i = 1; i <= 6; i++) {
            timeoutsAfter(Duration.ofSeconds(6L * i));
        }

        assertThat(sagaState(id)).isEqualTo("SCHEDULING_SHIPMENT");
        assertThat(commands(id)).filteredOn(c -> c.startsWith("ScheduleShipment")).hasSize(7);
        assertThat(commands(id)).noneMatch(c -> c.startsWith("Refund") || c.startsWith("Release"));
    }

    // ── orden, duplicados y cancelación ─────────────────────────────────

    @Test
    void aReplyThatDoesNotFitTheCurrentStepIsIgnored() {
        String id = placeOrder();

        receive(id, "PaymentCompleted");

        assertThat(sagaState(id)).isEqualTo("RESERVING_STOCK");
        List<Map<String, Object>> timeline = (List<Map<String, Object>>) view(id).get("timeline");
        assertThat(timeline.getLast()).containsEntry("applied", false);
    }

    @Test
    void aDuplicateReplyIsAppliedOnce() throws Exception {
        String id = placeOrder();
        String stockReserved = reply("StockReserved", id);

        saga.on(stockReserved);
        saga.on(stockReserved);

        assertThat(commands(id)).filteredOn(c -> c.startsWith("ChargePayment")).hasSize(1);
    }

    @Test
    void cancellingWhileChargingCompensatesAndIgnoresTheLatePayment() throws Exception {
        String id = placeOrder();
        receive(id, "StockReserved");

        given().post("/api/orders/" + id + "/cancel").then().statusCode(200);
        receive(id, "PaymentCompleted", "StockReleased", "PaymentRefunded");

        assertThat(commands(id)).contains("ReleaseStock→inventory.commands", "RefundPayment→payments.commands");
        assertThat(view(id)).containsEntry("status", "CANCELLED");
    }

    @Test
    void cannotCancelAfterThePivot() {
        String id = placeOrder();
        receive(id, "StockReserved", "PaymentCompleted");

        given().post("/api/orders/" + id + "/cancel").then().statusCode(409);
    }

    @Test
    void consumesRepliesFromKafka() {
        String id = placeOrder();

        connector.source("saga-in").send(reply("StockReserved", id));

        await().atMost(Duration.ofSeconds(10)).until(() -> "CHARGING".equals(sagaState(id)));
    }

    // ── lab 22: catálogo, identidad, eventos de dominio y traza ──────────

    /** Los eventos de dominio de ESTE pedido, como "Tipo:dato". */
    List<String> domainEvents(String orderId) throws Exception {
        relay.publishPending();
        List<String> out = new ArrayList<>();
        for (var message : connector.<String>sink("saga-out").received()) {
            String topic = message.getMetadata(OutgoingKafkaRecordMetadata.class).orElseThrow().getTopic();
            var event = json.readTree(message.getPayload());
            if (topic.equals("orders.events") && event.get("aggregateId").asText().equals(orderId)) {
                var payload = event.get("payload");
                out.add(event.get("type").asText() + ":" + (payload.has("status") ? payload.get("status").asText()
                    : payload.get("customerId").asText()) + ":v" + payload.get("version").asInt());
            }
        }
        return out;
    }

    @Test
    void thePriceComesFromTheCatalogNotFromTheBrowser() {
        given().contentType(ContentType.JSON)
            .body(Map.of("items", List.of(Map.of("sku", "INV-001", "quantity", 2, "unitPrice", 0.01))))
            .post("/api/orders").then().statusCode(202)
            .body("total", org.hamcrest.Matchers.equalTo(99.80f)).body("customerId", org.hamcrest.Matchers.equalTo("ana"));
        given().contentType(ContentType.JSON).body(Map.of("items", List.of(Map.of("sku", "NOPE", "quantity", 1))))
            .post("/api/orders").then().statusCode(422);
    }

    @Test
    void theCatalogIsPublic() {
        given().get("/api/catalog").then().statusCode(200).body("size()", org.hamcrest.Matchers.equalTo(6))
            .body("[0].name", org.hamcrest.Matchers.equalTo("Paraguas solar"));
    }

    @Test
    void domainEventsGoToOrdersEventsWithAGrowingVersion() throws Exception {
        String id = placeOrder();
        receive(id, "StockReserved", "PaymentCompleted", "ShipmentScheduled");

        assertThat(domainEvents(id)).containsExactly("OrderPlaced:ana:v1", "OrderStatusChanged:APPROVED:v2");
    }

    @Test
    void theRelayPutsTheStoredTraceparentAsAKafkaHeader() {
        String traceparent = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
        io.quarkus.narayana.jta.QuarkusTransaction.requiringNew().run(() ->
            io.quarkus.hibernate.orm.panache.Panache.getEntityManager().createNativeQuery(
                    "INSERT INTO outbox (id, topic, key, payload, traceparent) VALUES ('t-1', 'inventory.commands', 'k', '{}', ?1)")
                .setParameter(1, traceparent).executeUpdate());

        relay.publishPending();

        var sent = connector.<String>sink("saga-out").received().stream()
            .filter(m -> m.getMetadata(OutgoingKafkaRecordMetadata.class).orElseThrow().getKey().equals("k")).findFirst().orElseThrow();
        var header = sent.getMetadata(OutgoingKafkaRecordMetadata.class).orElseThrow().getHeaders().lastHeader("traceparent");
        assertThat(new String(header.value())).isEqualTo(traceparent);
    }

    @Test
    @TestSecurity(user = "carla", roles = "buyer")
    void eachCustomerSeesOnlyTheirOwnOrders() {
        String anas = saga.start("ana", List.of(new Order.Item("INV-001", "Paraguas solar", 1,
            new java.math.BigDecimal("49.90")))).id.toString();

        given().get("/api/orders/" + anas).then().statusCode(404);   // ajeno: ni se confirma que exista
        List<String> mine = given().get("/api/orders").then().statusCode(200).extract().path("id");
        assertThat(mine).doesNotContain(anas);
    }

    @Test
    @TestSecurity(user = "beto")
    void withoutTheBuyerRoleYouCannotBuy() {
        given().contentType(ContentType.JSON).body(Map.of("items", List.of(Map.of("sku", "INV-001", "quantity", 1))))
            .post("/api/orders").then().statusCode(403);
    }
}
