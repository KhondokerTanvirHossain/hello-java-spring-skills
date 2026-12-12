package com.elioo.appointment.core.base;

import java.util.UUID;

/**
 * What every domain object has (GUIDE §5, §9): an id, never null. A new record's {@code create(…)} assigns a
 * UUIDv7 with {@code Ids.newId()} (decided: D10); a stored row, or a copy of another service's record, keeps the
 * id it has. Read only: a domain object is built valid by its factory and never changed through setters
 * (decided: D5).
 */
public interface BaseDomain {

    UUID getId();
}
