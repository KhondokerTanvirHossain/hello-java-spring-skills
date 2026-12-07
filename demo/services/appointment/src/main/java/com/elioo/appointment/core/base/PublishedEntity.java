package com.elioo.appointment.core.base;

/** An entity whose changes are published (GUIDE §9, §16, P50): `version` is a publish counter, not @Version. */
public interface PublishedEntity extends BaseEntity {
    Long getVersion();
    void setVersion(Long version);
}
