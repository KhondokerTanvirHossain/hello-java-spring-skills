package com.elioo.appointment.core.base;

import java.util.UUID;

/**
 * What every domain object has (GUIDE §5, §9): an id, null until the object is stored. Read only:
 * a domain object is built valid by its factory and never changed through setters (decided: D5).
 */
public interface BaseDomain {

    UUID getId();
}
