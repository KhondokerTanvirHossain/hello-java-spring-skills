package com.elioo.appointment.core.tenancy;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.core.io.Resource;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The directory from a JSON array of {@code platform.tenant.v1} values (R2), for tests and local runs
 * ({@code elioo.tenancy.directory.source=file}). It reads the file once, when it starts, then the directory is caught
 * up. A file that is missing or is no array fails the start: a service never comes up ready on an empty directory.
 */
@Slf4j
public final class FileTenantSource implements TenantSource {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Resource file;
    private final TenantDirectory directory;
    private final AtomicBoolean running = new AtomicBoolean();

    public FileTenantSource(Resource file, TenantDirectory directory) {
        this.file = file;
        this.directory = directory;
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try (InputStream in = file.getInputStream()) {
            JsonNode records = JSON.readTree(in);
            if (!records.isArray()) {
                throw new IllegalStateException("The tenant file is not a JSON array");
            }
            for (JsonNode record : records) {
                directory.apply(record.path("id").asString(null), JSON.writeValueAsString(record));
            }
        } catch (IOException | JacksonException e) {
            running.set(false);
            throw new IllegalStateException("The tenant file cannot be read: " + e.getClass().getSimpleName());
        } catch (RuntimeException e) {
            running.set(false);
            throw e;
        }
        directory.markCaughtUp();
        log.info("Tenant directory read from file: tenants={}", directory.all().size());
    }

    @Override
    public void stop() {
        running.set(false);
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }
}
