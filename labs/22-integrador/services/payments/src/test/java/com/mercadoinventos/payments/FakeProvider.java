package com.mercadoinventos.payments;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * La pasarela, reducida a reglas por monto: más de 1000 → 402 (rechazo); 13.13 → 503 (caída); el resto → 201.
 * GET /count dice cuántos cobros recibió (el test lo lee por HTTP).
 */
public class FakeProvider implements QuarkusTestResourceLifecycleManager {

    private static final Pattern AMOUNT = Pattern.compile("\"amount\"\\s*:\\s*([0-9.]+)");
    private HttpServer server;
    private final AtomicInteger charges = new AtomicInteger();

    @Override
    public Map<String, String> start() {
        try {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/charges", exchange -> {
            charges.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Matcher m = AMOUNT.matcher(body);
            double amount = m.find() ? Double.parseDouble(m.group(1)) : 0;
            if (amount > 1000) {
                respond(exchange, 402, "{\"status\":\"DECLINED\",\"reason\":\"fondos insuficientes\"}");
            } else if (Math.abs(amount - 13.13) < 0.001) {
                respond(exchange, 503, "{\"error\":\"pasarela fuera de servicio\"}");
            } else {
                respond(exchange, 201, "{\"chargeId\":\"ch_test\",\"status\":\"APPROVED\"}");
            }
        });
        server.createContext("/count", exchange -> respond(exchange, 200, String.valueOf(charges.get())));
        server.start();
        String url = "http://localhost:" + server.getAddress().getPort();
        return Map.of("quarkus.rest-client.provider.url", url, "fake.provider.url", url);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Override
    public void stop() {
        server.stop(0);
    }
}
