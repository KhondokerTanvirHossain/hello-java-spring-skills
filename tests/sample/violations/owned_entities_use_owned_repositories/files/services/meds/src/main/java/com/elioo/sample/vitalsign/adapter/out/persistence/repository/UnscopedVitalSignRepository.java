package com.elioo.sample.vitalsign.adapter.out.persistence.repository;

import com.elioo.sample.core.base.GenericRepository;
import com.elioo.sample.vitalsign.adapter.out.persistence.entity.VitalSignEntity;

/**
 * Violation: an owned entity served by GenericRepository, whose findLiveById and update take no
 * owner, so any patient's row is one id away (accepted: P21).
 */
public interface UnscopedVitalSignRepository extends GenericRepository<VitalSignEntity> {
}
