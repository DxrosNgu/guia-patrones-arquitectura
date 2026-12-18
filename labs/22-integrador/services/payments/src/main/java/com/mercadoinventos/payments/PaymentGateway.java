package com.mercadoinventos.payments;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.core.Response;
import java.math.BigDecimal;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import org.eclipse.microprofile.faulttolerance.CircuitBreaker;
import org.eclipse.microprofile.faulttolerance.Retry;
import org.eclipse.microprofile.faulttolerance.Timeout;
import org.eclipse.microprofile.rest.client.inject.RestClient;

/**
 * El cobro contra la pasarela, con la resiliencia del lab 11:
 *
 * <ul>
 *   <li><b>Timeout</b> de 2 s por intento: una pasarela lenta no deja colgado al participante.</li>
 *   <li><b>Retry</b> 2 veces: tapa fallas sueltas. Es seguro porque la pasarela es idempotente
 *       (la clave es el id del pedido: reintentar nunca cobra dos veces).</li>
 *   <li><b>CircuitBreaker</b>: si la mitad de las últimas 4 llamadas falló, deja de intentar por 10 s y falla
 *       al instante. Un rechazo (402) NO cuenta como falla: la pasarela respondió bien.</li>
 * </ul>
 */
@ApplicationScoped
public class PaymentGateway {

    private final ProviderClient provider;

    PaymentGateway(@RestClient ProviderClient provider) {
        this.provider = provider;
    }

    @Timeout(value = 2, unit = ChronoUnit.SECONDS)
    @Retry(maxRetries = 2, delay = 200, abortOn = Declined.class)
    @CircuitBreaker(requestVolumeThreshold = 4, failureRatio = 0.5, delay = 10, delayUnit = ChronoUnit.SECONDS,
                    skipOn = Declined.class)
    public String charge(String orderId, BigDecimal amount) {
        try (Response response = provider.charge(new ProviderClient.ChargeRequest(orderId, orderId, amount))) {
            if (response.getStatus() == 402) {
                @SuppressWarnings("unchecked")
                Map<String, Object> body = response.readEntity(Map.class);
                throw new Declined(String.valueOf(body.getOrDefault("reason", "rechazado")));
            }
            if (response.getStatus() >= 300) {
                throw new IllegalStateException("La pasarela respondió " + response.getStatus());
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> body = response.readEntity(Map.class);
            return String.valueOf(body.get("chargeId"));
        }
    }

    /** La pasarela respondió y dijo que no: es una decisión de negocio, no una falla. */
    public static class Declined extends RuntimeException {
        public Declined(String reason) {
            super(reason);
        }
    }
}
