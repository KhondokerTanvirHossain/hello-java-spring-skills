package com.elioo.appointment.integration.base;

import java.time.Instant;
import java.util.UUID;

import org.springframework.data.annotation.CreatedBy;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.LastModifiedBy;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import com.elioo.appointment.core.base.OwnedEntity;
import com.elioo.appointment.core.base.PublishedEntity;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A test-only published row for the base layer's own test: the probe's columns plus the publish
 * counter {@code version} (GUIDE §9, P50). {@link BaseRepositoryIntegrationTest} creates its table
 * and drops it; it never ships in a service.
 */
@Table(schema = "appointment", name = "published_probe")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PublishedProbeEntity implements OwnedEntity, PublishedEntity {

    @Id
    private UUID id;

    @Column("owner_id")
    private UUID ownerId;

    @Column("label")
    private String label;

    @Column("recorded_at")
    private Instant recordedAt;

    @Column("kind")
    private ProbeEntity.Kind kind;

    @Column("ref_id")
    private UUID refId;

    @Column("version")
    private Long version;

    @CreatedBy
    @Column("created_by")
    private String createdBy;

    @CreatedDate
    @Column("created_at")
    private Instant createdAt;

    @LastModifiedBy
    @Column("updated_by")
    private String updatedBy;

    @LastModifiedDate
    @Column("updated_at")
    private Instant updatedAt;

    @Column("deleted_at")
    private Instant deletedAt;

    @Override
    public boolean isNew() {
        return createdAt == null;
    }
}
