package com.elioo.appointment.appointment.adapter.out.persistence.entity;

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
 * The appointment row (GUIDE §9), in the service's schema or, with tenancy, the tenant's (P51).
 * Owned by its patient (accepted: P21); the doctor it
 * is addressed to reaches it through the repository's doctor-scoped reads. Published (GUIDE §16,
 * accepted: P50): {@code version} is its publish counter, moved by every update of the base layer.
 */
@Table(name = "appointment")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AppointmentEntity implements OwnedEntity, PublishedEntity {

    @Id
    private UUID id;

    @Column("patient_id")
    private UUID patientId;

    @Column("doctor_id")
    private UUID doctorId;

    @Column("starts_at")
    private Instant startsAt;

    @Column("reason")
    private String reason;

    @Column("status")
    private String status;

    /** The publish counter (P50): 1 on insert, +1 in the statement of every update. */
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
