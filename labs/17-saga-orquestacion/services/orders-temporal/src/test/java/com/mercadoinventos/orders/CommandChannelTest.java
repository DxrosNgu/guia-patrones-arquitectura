package com.mercadoinventos.orders;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/** El puente comando → respuesta, sin Kafka: el "publicador" solo anota lo que se envió. */
class CommandChannelTest {

    private final List<String> published = new CopyOnWriteArrayList<>();
    private final CommandChannel channel = new CommandChannel((topic, key, json) -> published.add(topic + " " + key + " " + json));

    @Test
    void the_reply_reaches_whoever_sent_the_command() throws Exception {
        CompletableFuture<Optional<Envelope>> waiting = CompletableFuture.supplyAsync(() ->
            channel.request("payments.commands", "ChargePayment", "o-1", Map.of("total", 10), Duration.ofSeconds(5)));
        waitUntilPublished(1);

        assertThat(channel.deliver(reply("PaymentCompleted", "o-1"))).isTrue();

        assertThat(waiting.get().map(Envelope::type)).contains("PaymentCompleted");
        assertThat(published.getFirst()).startsWith("payments.commands o-1 ").contains("\"type\":\"ChargePayment\"");
    }

    @Test
    void a_refusal_answers_the_same_command() throws Exception {
        CompletableFuture<Optional<Envelope>> waiting = CompletableFuture.supplyAsync(() ->
            channel.request("inventory.commands", "ReserveStock", "o-2", Map.of(), Duration.ofSeconds(5)));
        waitUntilPublished(1);

        channel.deliver(reply("StockReservationFailed", "o-2"));

        assertThat(waiting.get().map(Envelope::type)).contains("StockReservationFailed");
    }

    @Test
    void nobody_waits_for_a_late_duplicated_or_unknown_reply() {
        assertThat(channel.deliver(reply("PaymentCompleted", "o-3"))).isFalse();
        assertThat(channel.deliver(reply("SomethingElse", "o-3"))).isFalse();
    }

    @Test
    void a_reply_for_another_order_or_another_step_does_not_count() throws Exception {
        CompletableFuture<Optional<Envelope>> waiting = CompletableFuture.supplyAsync(() ->
            channel.request("payments.commands", "ChargePayment", "o-4", Map.of(), Duration.ofMillis(800)));
        waitUntilPublished(1);

        assertThat(channel.deliver(reply("PaymentCompleted", "other-order"))).isFalse();
        assertThat(channel.deliver(reply("StockReserved", "o-4"))).isFalse();

        assertThat(waiting.get()).isEmpty();
    }

    @Test
    void without_a_reply_the_wait_ends_empty() {
        assertThat(channel.request("shipping.commands", "ScheduleShipment", "o-5", Map.of(), Duration.ofMillis(100))).isEmpty();
        assertThat(channel.deliver(reply("ShipmentScheduled", "o-5"))).as("ya nadie espera").isFalse();
    }

    @Test
    void a_retry_takes_over_the_wait_of_the_previous_attempt() throws Exception {
        CompletableFuture<Optional<Envelope>> first = CompletableFuture.supplyAsync(() ->
            channel.request("payments.commands", "ChargePayment", "o-6", Map.of(), Duration.ofMillis(500)));
        waitUntilPublished(1);
        CompletableFuture<Optional<Envelope>> retry = CompletableFuture.supplyAsync(() ->
            channel.request("payments.commands", "ChargePayment", "o-6", Map.of(), Duration.ofSeconds(5)));
        waitUntilPublished(2);

        assertThat(first.get()).as("el primer intento vence solo").isEmpty();
        assertThat(channel.deliver(reply("PaymentCompleted", "o-6"))).isTrue();
        assertThat(retry.get().map(Envelope::type)).contains("PaymentCompleted");
    }

    private void waitUntilPublished(int count) throws InterruptedException {
        for (int i = 0; i < 100 && published.size() < count; i++) {
            Thread.sleep(10);
        }
        assertThat(published).hasSize(count);
    }

    private static Envelope reply(String type, String orderId) {
        return Envelope.create(type, orderId, Map.of());
    }
}
