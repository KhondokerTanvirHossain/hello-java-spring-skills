package com.elioo.appointment.core.base;

import java.util.UUID;

import org.springframework.data.domain.Persistable;

/**
 * A persistence entity (GUIDE §9): a {@code uuid} id (decided: D10) the domain assigns when it
 * creates the object, and {@code isNew()} that the entity answers without side effects:
 * auditing asks it too, before the insert.
 */
public interface BaseEntity extends Persistable<UUID> {

    @Override
    UUID getId();

    void setId(UUID id);
}
