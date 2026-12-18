package com.mercadoinventos.gateway;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

/**
 * Opción A: el estado vive en el almacén clave-valor (KV) de Consul, como un JSON en una clave.
 *
 * <p>Para enterarse de los cambios se usa una <b>consulta bloqueante</b> de Consul: el GET lleva el índice
 * de la última versión vista ({@code ?index=N&wait=30s}) y Consul no responde hasta que la clave cambia
 * (o pasan 30 s). Así cada réplica se entera en milisegundos, sin consultar cada segundo.
 */
class ConsulSource implements MigrationSource {

    private static final Logger LOG = LoggerFactory.getLogger(ConsulSource.class);

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final String keyUrl;
    private final ObjectMapper json;

    ConsulSource(String consulUrl, String key, ObjectMapper json) {
        this.keyUrl = consulUrl.replaceAll("/$", "") + "/v1/kv/" + key;
        this.json = json;
    }

    @Override
    public String name() {
        return "consul";
    }

    @Override
    public Migration load() {
        for (int attempt = 1; ; attempt++) {
            try {
                // ?cas=0: crea la clave SOLO si no existe. Si dos réplicas arrancan a la vez, gana una.
                send(HttpRequest.newBuilder(URI.create(keyUrl + "?cas=0"))
                    .PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Migration.ofStage(1)))).build());
                HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(keyUrl + "?raw")).GET().build());
                return json.readValue(response.body(), Migration.class);
            } catch (IOException | RuntimeException e) {
                if (attempt >= 30) {
                    throw new IllegalStateException("Consul no responde en " + keyUrl, e);
                }
                LOG.warn("Consul todavía no responde ({}); reintento", e.getMessage());
                sleep(1000);
            }
        }
    }

    @Override
    public void save(Migration migration) {
        try {
            HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(keyUrl))
                .PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(migration))).build());
            if (!"true".equals(response.body().trim())) {
                throw new IllegalStateException("Consul no guardó el estado: " + response.body());
            }
        } catch (IOException e) {
            throw new IllegalStateException("Consul no responde: " + e.getMessage(), e);
        }
    }

    @Override
    public void watch(Consumer<Migration> onChange) {
        Thread watcher = new Thread(() -> {
            long index = 0;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    HttpResponse<String> response = send(HttpRequest
                        .newBuilder(URI.create(keyUrl + "?raw&wait=30s&index=" + index))
                        .timeout(Duration.ofSeconds(40)).GET().build());
                    long newIndex = Long.parseLong(response.headers().firstValue("X-Consul-Index").orElse("0"));
                    boolean changed = response.statusCode() == 200 && newIndex != index;
                    // Si el índice retrocede (Consul se reinició), se vuelve a empezar desde 0.
                    index = newIndex < index ? 0 : newIndex;
                    if (changed) {
                        try {
                            onChange.accept(json.readValue(response.body(), Migration.class));
                        } catch (RuntimeException e) {
                            // Alguien guardó algo inválido (por ejemplo, editando en la UI de Consul): se ignora
                            // y se espera el próximo cambio. Las rutas siguen con el último estado válido.
                            LOG.warn("El estado en Consul no es válido ({}); sigo con el último", e.getMessage());
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    LOG.warn("No pude leer el estado de Consul ({}); sigo con el último conocido", e.getMessage());
                    sleep(1000);
                }
            }
        }, "consul-migration-watch");
        watcher.setDaemon(true);
        watcher.start();
    }

    private HttpResponse<String> send(HttpRequest request) throws IOException {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrumpido", e);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
