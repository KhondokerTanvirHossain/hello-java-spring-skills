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

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * The appointment.appointment row (GUIDE §9). Owned by its patient (accepted: P21); the doctor it
 * is addressed to reaches it through the repository's doctor-scoped reads.
 */
@Table(schema = "appointment", name = "appointment")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AppointmentEntity implements OwnedEntity {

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
