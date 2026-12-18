package com.mercadoinventos.payments;

import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Response;
import java.math.BigDecimal;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

/** La pasarela de pagos EXTERNA (simulada, la del lab 11). Idempotente por idempotencyKey. */
@RegisterRestClient(configKey = "provider")
@Path("/charges")
public interface ProviderClient {

    record ChargeRequest(String idempotencyKey, String orderId, BigDecimal amount) {
    }

    @POST
    Response charge(ChargeRequest request);
}
