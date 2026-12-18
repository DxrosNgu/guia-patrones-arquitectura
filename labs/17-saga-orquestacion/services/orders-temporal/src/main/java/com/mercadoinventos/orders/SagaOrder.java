package com.mercadoinventos.orders;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Lo que recibe el workflow al empezar. Temporal lo guarda en la historia de la saga, así que es todo lo
 * que necesita para continuar (o repetirse) en cualquier worker.
 *
 * <p>Los plazos viajan AQUÍ y no se leen de la configuración dentro del workflow: el código de un workflow
 * tiene que dar el mismo resultado cada vez que Temporal lo vuelve a ejecutar, y la configuración puede
 * cambiar entre una ejecución y otra.
 *
 * @param stepTimeout cuánto se espera la respuesta de un participante antes de reenviar el comando
 * @param maxAttempts intentos de un paso ANTES del pivote; después se abandona la saga y se compensa
 */
public record SagaOrder(String id, String customerId, List<Item> items, BigDecimal total, String currency,
                        Instant createdAt, Duration stepTimeout, int maxAttempts) {

    public record Item(String sku, int quantity, BigDecimal unitPrice) {
    }

    static SagaOrder create(String id, String customerId, List<Item> items, Instant now,
                            Duration stepTimeout, int maxAttempts) {
        BigDecimal total = items.stream()
            .map(i -> i.unitPrice().multiply(BigDecimal.valueOf(i.quantity())))
            .reduce(BigDecimal.ZERO, BigDecimal::add);
        return new SagaOrder(id, customerId, List.copyOf(items), total, "PEN", now, stepTimeout, maxAttempts);
    }
}
