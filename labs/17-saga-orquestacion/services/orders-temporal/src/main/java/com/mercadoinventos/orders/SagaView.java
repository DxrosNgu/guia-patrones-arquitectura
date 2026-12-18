package com.mercadoinventos.orders;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * Lo que la API devuelve de un pedido. Tiene la MISMA forma que en el orquestador hecho a mano, así que la
 * UI del lab y su smoke.sh funcionan sin cambios con las dos variantes.
 */
public record SagaView(String id, String customerId, String status, State sagaState, int attempts,
                       String pendingCompensations, BigDecimal total, String currency, List<SagaOrder.Item> items,
                       Instant createdAt, Instant updatedAt, List<Entry> timeline) {

    public enum State {
        RESERVING_STOCK, CHARGING, SCHEDULING_SHIPMENT, COMPENSATING, APPROVED, REJECTED, CANCELLED, EXPIRED;

        boolean isFinal() {
            return ordinal() >= APPROVED.ordinal();
        }
    }

    /** Un paso de la línea de tiempo. {@code applied = false}: la respuesta llegó, pero no se usó. */
    public record Entry(int id, Instant at, String eventType, String description, boolean applied) {
    }

    SagaView withoutTimeline() {
        return new SagaView(id, customerId, status, sagaState, attempts, pendingCompensations, total, currency,
            items, createdAt, updatedAt, null);
    }
}
