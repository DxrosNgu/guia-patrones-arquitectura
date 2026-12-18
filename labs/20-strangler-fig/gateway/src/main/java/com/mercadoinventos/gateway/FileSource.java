package com.mercadoinventos.gateway;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

/**
 * Opción B: el estado vive en un archivo JSON (config/migration.json). Se cambia EDITANDO el archivo, no
 * por API: el cambio queda versionado como cualquier configuración. El gateway mira la fecha del archivo
 * cada segundo y lo relee si cambió. Si el JSON está mal escrito, se queda con el último estado válido.
 */
class FileSource implements MigrationSource {

    private static final Logger LOG = LoggerFactory.getLogger(FileSource.class);

    private final Path file;
    private final ObjectMapper json;
    private final FileTime modifiedAtStart;

    FileSource(String file, ObjectMapper json) {
        this.file = Path.of(file);
        this.json = json;
        // La fecha se anota ANTES del primer load(). Si el hilo del watcher la leyera al arrancar, una
        // edición hecha justo entre el load() y ese momento quedaría como "ya vista" y nunca se aplicaría.
        this.modifiedAtStart = modified();
    }

    @Override
    public String name() {
        return "file:" + file;
    }

    @Override
    public Migration load() {
        try {
            return json.readValue(Files.readString(file), Migration.class);
        } catch (IOException e) {
            throw new IllegalStateException("No pude leer " + file, e);
        }
    }

    @Override
    public void save(Migration migration) {
        throw new ReadOnlyException("En modo archivo, el estado se cambia editando " + file + " (el gateway lo relee solo)");
    }

    @Override
    public void watch(Consumer<Migration> onChange) {
        Thread watcher = new Thread(() -> {
            FileTime seen = modifiedAtStart;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                FileTime now = modified();
                if (now != null && !now.equals(seen)) {
                    seen = now;
                    try {
                        onChange.accept(load());
                    } catch (RuntimeException e) {
                        LOG.warn("{} no es un estado válido ({}); sigo con el último", file, e.getMessage());
                    }
                }
            }
        }, "file-migration-watch");
        watcher.setDaemon(true);
        watcher.start();
    }

    private FileTime modified() {
        try {
            return Files.getLastModifiedTime(file);
        } catch (IOException e) {
            return null;
        }
    }
}
