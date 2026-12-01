package com.elioo.appointment.doctor.adapter.out.persistence.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mapstruct.factory.Mappers;

import com.elioo.appointment.doctor.domain.Doctor;

/** Domain → entity → domain keeps every field (GUIDE §9, decided: D9). */
@DisplayName("DoctorEntityMapper")
class DoctorEntityMapperTest {

    private final DoctorEntityMapper mapper = Mappers.getMapper(DoctorEntityMapper.class);

    @Test
    @DisplayName("a round trip keeps every field")
    void roundTripKeepsEveryField() {
        UUID id = UUID.fromString("00000000-0000-7000-8000-000000000002");
        Instant created = Instant.parse("2026-11-30T08:00:00Z");
        Instant deleted = Instant.parse("2026-11-30T10:00:00Z");
        Doctor original = Doctor.restore(id, "user-d", "Dr. Nusrat", "Cardiology", "user-d", created, "user-d", created, deleted);

        Doctor back = mapper.toDomain(mapper.toEntity(original));

        assertThat(back.getId()).isEqualTo(id);
        assertThat(back.getUserId()).isEqualTo("user-d");
        assertThat(back.getFullName()).isEqualTo("Dr. Nusrat");
        assertThat(back.getSpecialty()).isEqualTo("Cardiology");
        assertThat(back.getCreatedBy()).isEqualTo("user-d");
        assertThat(back.getCreatedAt()).isEqualTo(created);
        assertThat(back.getUpdatedAt()).isEqualTo(created);
        assertThat(back.getDeletedAt()).isEqualTo(deleted);
    }
}
