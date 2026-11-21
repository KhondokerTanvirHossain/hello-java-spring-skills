package com.elioo.sample.vitalsign.adapter.out.persistence.repository;

import java.util.UUID;

import org.springframework.data.r2dbc.repository.R2dbcRepository;

import com.elioo.sample.vitalsign.adapter.out.persistence.entity.VitalSignEntity;

/** Violation support: a repository that still exposes Spring Data's unfiltered reads. */
public interface LegacyVitalSignRepository extends R2dbcRepository<VitalSignEntity, UUID> {
}
