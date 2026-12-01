package com.elioo.sample.vitalsign.adapter.out.persistence;

import com.elioo.sample.vitalsign.adapter.out.persistence.entity.VitalSignEntity;
import com.elioo.sample.vitalsign.adapter.out.persistence.repository.LegacyVitalSignRepository;

/** Violation: findAll returns soft-deleted rows too, and every owner's. */
public final class VitalSignArchive {

    private VitalSignArchive() {
    }

    public static Iterable<VitalSignEntity> everything(LegacyVitalSignRepository repository) {
        return repository.findAll();
    }
}
