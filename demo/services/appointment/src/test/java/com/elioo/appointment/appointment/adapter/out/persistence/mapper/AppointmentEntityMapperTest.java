package com.elioo.appointment.appointment.adapter.out.persistence.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mapstruct.factory.Mappers;

import com.elioo.appointment.appointment.adapter.out.persistence.entity.AppointmentEntity;
import com.elioo.appointment.appointment.domain.Appointment;
import com.elioo.appointment.appointment.domain.AppointmentStatus;

/** Domain → entity → domain keeps every field, asserted one by one (GUIDE §9, decided: D9). */
@DisplayName("AppointmentEntityMapper")
class AppointmentEntityMapperTest {

    private final AppointmentEntityMapper mapper = Mappers.getMapper(AppointmentEntityMapper.class);

    @Test
    @DisplayName("a round trip keeps every field, the status as its name")
    void roundTripKeepsEveryField() {
        UUID id = UUID.fromString("00000000-0000-7000-8000-0000000000aa");
        UUID patientId = UUID.fromString("00000000-0000-7000-8000-000000000001");
        UUID doctorId = UUID.fromString("00000000-0000-7000-8000-000000000002");
        Instant starts = Instant.parse("2026-12-03T09:30:00Z");
        Instant created = Instant.parse("2026-11-30T08:00:00Z");
        Instant updated = Instant.parse("2026-11-30T09:00:00Z");
        Instant deleted = Instant.parse("2026-11-30T10:00:00Z");
        Appointment original = Appointment.restore(id, 3L, patientId, doctorId, starts, "checkup", AppointmentStatus.CONFIRMED,
                "user-p", created, "user-d", updated, deleted);

        AppointmentEntity entity = mapper.toEntity(original);
        Appointment back = mapper.toDomain(entity);

        assertThat(entity.getStatus()).isEqualTo("CONFIRMED");
        assertThat(back.getId()).isEqualTo(id);
        assertThat(entity.getVersion()).isEqualTo(3L);
        assertThat(back.getVersion()).isEqualTo(3L);
        assertThat(back.getPatientId()).isEqualTo(patientId);
        assertThat(back.getDoctorId()).isEqualTo(doctorId);
        assertThat(back.getStartsAt()).isEqualTo(starts);
        assertThat(back.getReason()).isEqualTo("checkup");
        assertThat(back.getStatus()).isEqualTo(AppointmentStatus.CONFIRMED);
        assertThat(back.getCreatedBy()).isEqualTo("user-p");
        assertThat(back.getCreatedAt()).isEqualTo(created);
        assertThat(back.getUpdatedBy()).isEqualTo("user-d");
        assertThat(back.getUpdatedAt()).isEqualTo(updated);
        assertThat(back.getDeletedAt()).isEqualTo(deleted);
    }
}
