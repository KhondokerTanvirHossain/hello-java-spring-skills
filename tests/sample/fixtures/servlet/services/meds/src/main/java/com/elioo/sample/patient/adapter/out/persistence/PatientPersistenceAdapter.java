package com.elioo.sample.patient.adapter.out.persistence;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.elioo.sample.patient.application.port.out.PatientPersistencePort;
import com.elioo.sample.patient.domain.Patient;

import lombok.RequiredArgsConstructor;

/** Sample fixture: reads the owner by identity, live rows only. */
@Component
@RequiredArgsConstructor
public class PatientPersistenceAdapter implements PatientPersistencePort {

    private final JdbcClient jdbcClient;

    @Override
    public Optional<Patient> findLiveByIdentity(String identity) {
        return jdbcClient.sql("SELECT id, identity FROM meds.patient WHERE identity = :identity AND deleted_at IS NULL")
                .param("identity", identity)
                .query((row, rowNum) -> new Patient(row.getObject("id", UUID.class), row.getString("identity")))
                .optional();
    }
}
