package com.elioo.sample.vitalsign.adapter.out.persistence.entity;

import com.elioo.sample.core.base.BaseEntity;

/**
 * Violation: a copy of another service's row is a BaseEntity. A copy has the owner's id and no
 * audit columns (P50).
 */
public abstract class VitalSignViewEntity implements BaseEntity {
}
