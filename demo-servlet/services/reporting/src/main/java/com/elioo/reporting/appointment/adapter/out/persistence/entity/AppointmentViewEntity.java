package com.elioo.reporting.appointment.adapter.out.persistence.entity;

import java.time.Instant;
import java.util.UUID;

import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * The appointment_view row (GUIDE §9, §16, accepted: P50; with tenancy in the tenant's schema, P51):
 * a copy of appointment's Appointment, not a {@code BaseEntity}. Its id is the owner's, it has no audit columns, and it is
 * written only by the listener's version-conditional statements ({@code ViewSql}), never saved.
 * {@code deleted} marks a {@code DELETED} event until its tombstone removes the row; the data
 * columns are then null.
 */
@Table(name = "appointment_view")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AppointmentViewEntity {

    @Id
    private UUID id;

    @Column("doctor_id")
    private UUID doctorId;

    @Column("patient_id")
    private UUID patientId;

    @Column("starts_at")
    private Instant startsAt;

    @Column("status")
    private String status;

    @Column("source_version")
    private Long sourceVersion;

    @Column("deleted")
    private boolean deleted;
}
