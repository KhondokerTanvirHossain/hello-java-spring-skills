package com.elioo.appointment.doctor.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

/** A doctor profile's rules, both directions, at their boundaries (GUIDE §5, §11). */
@DisplayName("Doctor")
class DoctorTest {

    @Test
    @DisplayName("register() accepts a specialty of exactly the maximum length and strips both fields")
    void acceptsLongestSpecialty() {
        String longest = "c".repeat(Doctor.SPECIALTY_MAX_LENGTH);

        Doctor doctor = Doctor.register("user-d", " Dr. Nusrat ", longest);

        assertThat(doctor.getFullName()).isEqualTo("Dr. Nusrat");
        assertThat(doctor.getSpecialty()).hasSize(Doctor.SPECIALTY_MAX_LENGTH);
        assertThat(doctor.getId().version()).isEqualTo(7);
    }

    @Test
    @DisplayName("register() refuses a specialty one character over the maximum, and a blank one")
    void refusesBadSpecialty() {
        String tooLong = "c".repeat(Doctor.SPECIALTY_MAX_LENGTH + 1);

        assertThatThrownBy(() -> Doctor.register("user-d", "Dr. Nusrat", tooLong))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID));
        assertThatThrownBy(() -> Doctor.register("user-d", "Dr. Nusrat", " "))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID));
    }

    @Test
    @DisplayName("register() refuses a blank name")
    void refusesBlankName() {
        assertThatThrownBy(() -> Doctor.register("user-d", "", "Cardiology"))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID));
    }

    @Test
    @DisplayName("withProfile() keeps the id and applies the same rules")
    void withProfileAppliesRules() {
        Doctor doctor = Doctor.register("user-d", "Dr. Nusrat", "Cardiology");

        assertThat(doctor.withProfile("Dr. Nusrat Jahan", "Neurology").getId()).isEqualTo(doctor.getId());
        assertThatThrownBy(() -> doctor.withProfile("Dr. Nusrat", ""))
                .isInstanceOf(AppException.class);
    }

    @Test
    @DisplayName("toString() prints the id only")
    void toStringPrintsIdOnly() {
        Doctor doctor = Doctor.register("user-d", "Dr. Nusrat", "Cardiology");

        assertThat(doctor.toString()).isEqualTo("Doctor[id=" + doctor.getId() + "]").doesNotContain("Nusrat");
    }
}
