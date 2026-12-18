package com.mercadoinventos.gateway;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/** Elige de dónde sale el estado de la migración, según MIGRATION_SOURCE (memory, consul o file). */
@Configuration
class MigrationSourceConfig {

    @Bean
    MigrationSource migrationSource(@Value("${migration.source}") String source,
                                    @Value("${migration.consul.url}") String consulUrl,
                                    @Value("${migration.consul.key}") String consulKey,
                                    @Value("${migration.file}") String file,
                                    ObjectMapper json) {
        return switch (source) {
            case "memory" -> new MemorySource();
            case "consul" -> new ConsulSource(consulUrl, consulKey, json);
            case "file" -> new FileSource(file, json);
            default -> throw new IllegalArgumentException("MIGRATION_SOURCE debe ser memory, consul o file: " + source);
        };
    }
}
