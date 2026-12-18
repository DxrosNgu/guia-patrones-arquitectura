package com.mercadoinventos.orders;

import io.temporal.activity.ActivityInterface;

/**
 * Los participantes, vistos desde el workflow: cada comando del lab 17 es una ACTIVIDAD de Temporal.
 *
 * <p>Una actividad es el código que puede fallar o tardar (red, otros servicios). Temporal le pone el plazo,
 * la reintenta según su {@code RetryOptions} y guarda su resultado. El workflow la llama como a un método
 * normal. Los nombres de los métodos son los de los comandos, así que la UI de Temporal muestra
 * {@code ReserveStock}, {@code ChargePayment}, etc.
 *
 * <p>Cada método devuelve el detalle de la respuesta (el código de seguimiento del envío, por ejemplo) o
 * lanza un error NO reintentable si el participante respondió que no (sin stock, pago rechazado...).
 */
public interface Participants {

    /** Los tipos de error que son una respuesta de negocio, no una falla técnica: no se reintentan. */
    String STOCK_RESERVATION_FAILED = "StockReservationFailed";
    String PAYMENT_FAILED = "PaymentFailed";
    String SHIPMENT_FAILED = "ShipmentFailed";

    @ActivityInterface
    interface Inventory {
        String reserveStock(SagaOrder order);

        String releaseStock(String orderId);
    }

    @ActivityInterface
    interface Payments {
        String chargePayment(SagaOrder order);

        String refundPayment(String orderId);
    }

    @ActivityInterface
    interface Shipping {
        String scheduleShipment(SagaOrder order);
    }
}
