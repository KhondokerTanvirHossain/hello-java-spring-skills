package com.elioo.sample.vitalsign.adapter.out.persistence.repository;

import java.util.UUID;

import org.springframework.data.repository.CrudRepository;

import com.elioo.sample.vitalsign.adapter.out.persistence.entity.VitalSignEntity;

/** Violation support: a repository that still exposes Spring Data's unfiltered reads. */
public interface LegacyVitalSignRepository extends CrudRepository<VitalSignEntity, UUID> {
}
