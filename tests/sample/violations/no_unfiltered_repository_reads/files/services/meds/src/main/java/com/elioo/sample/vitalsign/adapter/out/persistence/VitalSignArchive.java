package com.elioo.sample.vitalsign.adapter.out.persistence;

import java.util.UUID;

import com.elioo.sample.vitalsign.adapter.out.persistence.entity.VitalSignEntity;
import com.elioo.sample.vitalsign.adapter.out.persistence.repository.LegacyVitalSignRepository;

import reactor.core.publisher.Mono;

/** Violation: findById returns soft-deleted rows too. */
public final class VitalSignArchive {

    private VitalSignArchive() {
    }

    public static Mono<VitalSignEntity> find(LegacyVitalSignRepository repository, UUID id) {
        return repository.findById(id);
    }
}
