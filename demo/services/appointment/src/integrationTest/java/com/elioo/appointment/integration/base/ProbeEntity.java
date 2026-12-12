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

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A test-only row for the base layer's own test: owned, soft-deletable and audited, like every
 * slice's entity (GUIDE §9). {@link BaseRepositoryIntegrationTest} creates its table and drops it;
 * it never ships in a service.
 */
@Table(schema = "appointment", name = "base_probe")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ProbeEntity implements OwnedEntity {

    @Id
    private UUID id;

    @Column("owner_id")
    private UUID ownerId;

    @Column("label")
    private String label;

    @Column("recorded_at")
    private Instant recordedAt;

    @Column("kind")
    private Kind kind;

    @Column("ref_id")
    private UUID refId;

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

    /** Stored as its name in a text column, as a slice's enum is. */
    public enum Kind {
        A,
        B
    }

    @Override
    public boolean isNew() {
        return createdAt == null;
    }
}
