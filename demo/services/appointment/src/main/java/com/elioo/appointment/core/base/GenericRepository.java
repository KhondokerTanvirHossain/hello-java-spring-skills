package com.elioo.appointment.core.base;

import java.util.UUID;

import org.springframework.data.repository.NoRepositoryBean;
import org.springframework.data.repository.Repository;

import reactor.core.publisher.Mono;

/**
 * The base of every R2DBC repository (GUIDE §9).
 *
 * <p>Extends the Spring Data marker {@link Repository}, not {@code R2dbcRepository}: the
 * inherited reads ({@code findById}, {@code findAll}) skip the soft-delete filter, so they are
 * not in this API at all. Reads go through {@link GenericRepositoryCustom}, which every
 * repository gets from its {@code {Name}Impl} fragment extending {@link BaseRepositoryCustomImpl}.
 * Spring Data routes the declared {@code save} to its base implementation.
 */
@NoRepositoryBean
public interface GenericRepository<T extends BaseEntity> extends Repository<T, UUID>, GenericRepositoryCustom<T> {

    /** INSERT when {@code isNew()} is true (no {@code createdAt} yet), UPDATE otherwise; auditing fills the audit columns. */
    <S extends T> Mono<S> save(S entity);
}
