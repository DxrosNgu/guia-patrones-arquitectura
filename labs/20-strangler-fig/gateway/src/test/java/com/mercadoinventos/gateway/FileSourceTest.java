package com.mercadoinventos.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** Opción B: el estado sale de un archivo, y el gateway lo relee cuando cambia. */
class FileSourceTest {

    private static void write(Path file, String json, long secondsAhead) throws Exception {
        Files.writeString(file, json);
        // La fecha del archivo es la señal de cambio: se adelanta para no depender de la resolución del disco.
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().plusSeconds(secondsAhead)));
    }

    @Test
    void the_gateway_follows_the_file_and_ignores_a_broken_edit() throws Exception {
        Path file = Files.createTempFile("migration", ".json");
        write(file, "{\"stage\":1,\"catalog\":\"LEGACY\",\"ordersToNewPercent\":0,\"legacyEnabled\":true}", 0);
        MigrationState state = new MigrationState(new FileSource(file.toString(), JsonMapper.builder().build()));
        assertThat(state.catalogOnNew()).isFalse();

        write(file, "{\"stage\":2,\"catalog\":\"NEW\",\"ordersToNewPercent\":0,\"legacyEnabled\":true}", 5);
        waitUntil(state::catalogOnNew);

        write(file, "{\"stage\": esto no es JSON", 10);
        Thread.sleep(2500);
        assertThat(state.catalogOnNew()).as("con un archivo roto, se queda con el último estado válido").isTrue();
    }

    @Test
    void an_edit_between_the_first_read_and_the_watcher_start_is_not_lost(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("migration.json");
        write(file, "{\"stage\":1,\"catalog\":\"LEGACY\",\"ordersToNewPercent\":0,\"legacyEnabled\":true}", 0);
        FileSource source = new FileSource(file.toString(), JsonMapper.builder().build());
        source.load();

        // Lo mismo que pasa si el hilo del watcher tarda en arrancar y alguien edita justo en ese momento.
        write(file, "{\"stage\":2,\"catalog\":\"NEW\",\"ordersToNewPercent\":0,\"legacyEnabled\":true}", 5);
        AtomicReference<Migration> seen = new AtomicReference<>();
        source.watch(seen::set);

        waitUntil(() -> seen.get() != null);
        assertThat(seen.get().stage()).isEqualTo(2);
    }

    @Test
    void in_file_mode_the_api_cannot_change_the_state(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("migration.json");
        write(file, "{\"stage\":1,\"catalog\":\"LEGACY\",\"ordersToNewPercent\":0,\"legacyEnabled\":true}", 0);
        MigrationState state = new MigrationState(new FileSource(file.toString(), JsonMapper.builder().build()));

        assertThatThrownBy(() -> state.applyStage(3)).isInstanceOf(MigrationSource.ReadOnlyException.class);
        assertThat(state.view()).containsEntry("stage", 1);
    }

    static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        for (int i = 0; i < 50; i++) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("No ocurrió a tiempo");
    }
}
