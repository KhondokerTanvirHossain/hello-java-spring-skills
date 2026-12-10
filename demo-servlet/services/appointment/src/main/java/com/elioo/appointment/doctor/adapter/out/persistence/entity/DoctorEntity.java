package com.elioo.appointment.doctor.adapter.out.persistence.entity;

import java.time.Instant;
import java.util.UUID;

import org.springframework.data.annotation.CreatedBy;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.LastModifiedBy;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import com.elioo.appointment.core.base.BaseEntity;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * The doctor row (GUIDE §9), in the service's schema or, with tenancy, the tenant's (P51).
 * A directory entry patients may read, so not an
 * {@code OwnedEntity}; the doctor's own edits go by {@code user_id}, the token subject.
 */
@Table(name = "doctor")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class DoctorEntity implements BaseEntity {

    @Id
    private UUID id;

    @Column("user_id")
    private String userId;

    @Column("full_name")
    private String fullName;

    @Column("specialty")
    private String specialty;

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
