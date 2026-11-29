package com.elioo.appointment.core.base;

/**
 * An entity whose every row belongs to someone: a patient's vital sign, a doctor's note (GUIDE §9,
 * accepted: P21). Its repository extends {@link OwnedRepository}, which reads and writes a row only
 * together with its owner; {@code GenericRepository}'s bare-id methods are not available for it
 * ({@code ArchitectureTest.owned_entities_use_owned_repositories}). The owner column is named by
 * the repository's {@code Impl} fragment ({@link OwnedRepositoryCustomImpl}).
 */
public interface OwnedEntity extends BaseEntity {
}
