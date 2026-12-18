package com.mercadoinventos.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import tools.jackson.databind.json.JsonMapper;

/** Opción A: dos réplicas del gateway, un solo estado en Consul. */
class ConsulSourceTest {

    static final GenericContainer<?> CONSUL = new GenericContainer<>("hashicorp/consul:2.1.0")
        .withCommand("agent", "-dev", "-client=0.0.0.0")
        .withExposedPorts(8500)
        .waitingFor(Wait.forLogMessage(".*Synced node info.*", 1));

    static {
        CONSUL.start();
    }

    @AfterAll
    static void stop() {
        CONSUL.stop();
    }

    private static MigrationState replica(String key) {
        String url = "http://" + CONSUL.getHost() + ":" + CONSUL.getMappedPort(8500);
        return new MigrationState(new ConsulSource(url, key, JsonMapper.builder().build()));
    }

    @Test
    void a_change_made_on_one_replica_reaches_the_other() throws Exception {
        MigrationState gateway1 = replica("test/replicas");
        MigrationState gateway2 = replica("test/replicas");
        assertThat(gateway2.view()).containsEntry("stage", 1).containsEntry("source", "consul");

        gateway1.applyStage(4);

        FileSourceTest.waitUntil(() -> Integer.valueOf(4).equals(gateway2.view().get("stage")));
        assertThat(gateway2.orderToNew()).isTrue();
    }

    @Test
    void a_replica_that_starts_later_does_not_overwrite_the_current_state() {
        replica("test/late-start").applyStage(3);

        MigrationState late = replica("test/late-start");

        assertThat(late.view()).containsEntry("stage", 3);
    }
}
