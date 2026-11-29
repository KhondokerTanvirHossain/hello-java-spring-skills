package com.elioo.appointment.core.base;

import java.util.UUID;

import org.springframework.data.repository.NoRepositoryBean;
import org.springframework.data.repository.Repository;

import reactor.core.publisher.Mono;

/**
 * The base of an owned entity's repository (GUIDE §9, accepted: P21). Unlike
 * {@link GenericRepository} it has no {@code findLiveById(id)} and no {@code update(id, fields)}:
 * every read and write names the owner, so "someone else's record" is not one id away. Its
 * {@code {Name}Impl} fragment extends {@link OwnedRepositoryCustomImpl}.
 */
@NoRepositoryBean
public interface OwnedRepository<T extends OwnedEntity> extends Repository<T, UUID>, OwnedRepositoryCustom<T> {

    /** INSERT when {@code isNew()} is true (no {@code createdAt} yet), UPDATE otherwise; auditing fills the audit columns. */
    <S extends T> Mono<S> save(S entity);
}
