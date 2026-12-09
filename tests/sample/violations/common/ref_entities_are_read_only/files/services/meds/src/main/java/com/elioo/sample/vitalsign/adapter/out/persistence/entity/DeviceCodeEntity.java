package com.elioo.sample.vitalsign.adapter.out.persistence.entity;

import org.springframework.data.relational.core.mapping.Table;

import com.elioo.sample.core.base.BaseEntity;

/**
 * Violation (P51): a ref entity is a BaseEntity, so a slice could save it. The ref schema is shared by every tenant and
 * written only by import jobs.
 */
@Table(schema = "ref", name = "device_code")
public abstract class DeviceCodeEntity implements BaseEntity {
}
