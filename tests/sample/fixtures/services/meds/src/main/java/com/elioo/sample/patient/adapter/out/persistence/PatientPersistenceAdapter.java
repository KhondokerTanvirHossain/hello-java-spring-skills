package com.elioo.sample.patient.adapter.out.persistence;

import java.util.UUID;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;

import com.elioo.sample.patient.application.port.out.PatientPersistencePort;
import com.elioo.sample.patient.domain.Patient;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/** Sample fixture: reads the owner by identity, live rows only. */
@Component
@RequiredArgsConstructor
public class PatientPersistenceAdapter implements PatientPersistencePort {

    private final DatabaseClient databaseClient;

    @Override
    public Mono<Patient> findLiveByIdentity(String identity) {
        return databaseClient.sql("SELECT id, identity FROM meds.patient WHERE identity = :identity AND deleted_at IS NULL")
                .bind("identity", identity)
                .map(row -> new Patient(UUID.fromString(row.get("id", String.class)), row.get("identity", String.class)))
                .one();
    }
}
