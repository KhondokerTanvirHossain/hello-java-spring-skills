package com.elioo.appointment.patient.adapter.out.persistence.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mapstruct.factory.Mappers;

import com.elioo.appointment.patient.domain.Patient;

/** Domain → entity → domain keeps every field (GUIDE §9, decided: D9). */
@DisplayName("PatientEntityMapper")
class PatientEntityMapperTest {

    private final PatientEntityMapper mapper = Mappers.getMapper(PatientEntityMapper.class);

    @Test
    @DisplayName("a round trip keeps every field")
    void roundTripKeepsEveryField() {
        UUID id = UUID.fromString("00000000-0000-7000-8000-000000000001");
        Instant created = Instant.parse("2026-11-30T08:00:00Z");
        Instant updated = Instant.parse("2026-11-30T09:00:00Z");
        Patient original = Patient.restore(id, "user-p", "Rahim", LocalDate.parse("1990-04-12"), "user-p", created,
                "user-p", updated, null);

        Patient back = mapper.toDomain(mapper.toEntity(original));

        assertThat(back.getId()).isEqualTo(id);
        assertThat(back.getUserId()).isEqualTo("user-p");
        assertThat(back.getFullName()).isEqualTo("Rahim");
        assertThat(back.getDateOfBirth()).isEqualTo(LocalDate.parse("1990-04-12"));
        assertThat(back.getCreatedBy()).isEqualTo("user-p");
        assertThat(back.getCreatedAt()).isEqualTo(created);
        assertThat(back.getUpdatedBy()).isEqualTo("user-p");
        assertThat(back.getUpdatedAt()).isEqualTo(updated);
        assertThat(back.getDeletedAt()).isNull();
    }
}
