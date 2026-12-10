package com.elioo.tenants.cli;

import org.springframework.boot.ApplicationArguments;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.elioo.tenants.RunMode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * The migrate run mode (GUIDE §17): Liquibase has already run on the owner's DataSource when the
 * context was made ({@code application-owner.properties} turns it on); this confirms the result and
 * exits 0. A failed changeset fails the start itself, so no exit code of this class hides one.
 */
@Component
@RequiredArgsConstructor
@Slf4j
class MigrateRun implements RunModeRunner {

    private final JdbcClient jdbcClient;

    @Override
    public RunMode mode() {
        return RunMode.MIGRATE;
    }

    @Override
    public int run(ApplicationArguments arguments) {
        Long applied = jdbcClient.sql("SELECT count(*) FROM databasechangelog").query(Long.class).single();
        log.info("Migration complete: {} changesets applied", applied);
        return 0;
    }
}
