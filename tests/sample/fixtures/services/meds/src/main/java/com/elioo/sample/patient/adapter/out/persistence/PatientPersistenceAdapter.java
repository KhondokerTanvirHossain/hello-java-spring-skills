package com.elioo.sample.patient.adapter.out.persistence;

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
                .map(row -> Patient.builder()
                        .id(row.get("id", String.class))
                        .identity(row.get("identity", String.class))
                        .build())
                .one();
    }
}
