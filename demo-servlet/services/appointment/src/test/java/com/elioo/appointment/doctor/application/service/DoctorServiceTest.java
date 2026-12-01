package com.elioo.appointment.doctor.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mapstruct.factory.Mappers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.doctor.application.mapper.DoctorResponseMapper;
import com.elioo.appointment.doctor.application.port.in.dto.request.DoctorProfileRequestDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorSummaryDto;
import com.elioo.appointment.doctor.application.port.out.DoctorPersistencePort;
import com.elioo.appointment.doctor.domain.Doctor;

@ExtendWith(MockitoExtension.class)
@DisplayName("DoctorService")
class DoctorServiceTest {

    private static final Caller CALLER = new Caller("user-d", Set.of("DOCTOR"));
    private static final Instant NOW = Instant.parse("2026-11-30T08:00:00Z");

    @Mock
    private DoctorPersistencePort port;

    private DoctorService service;

    @BeforeEach
    void setUp() {
        service = new DoctorService(port, Mappers.getMapper(DoctorResponseMapper.class), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static ErrorCode codeOf(Throwable e) {
        return ((AppException) e).getErrorCode();
    }

    @Test
    @DisplayName("register() stores the caller's profile")
    void registers() {
        when(port.create(any(Doctor.class))).thenAnswer(call -> call.getArgument(0));

        assertThat(service.register(CALLER, new DoctorProfileRequestDto("Dr. Nusrat", "Cardiology")).specialty())
                .isEqualTo("Cardiology");
    }

    @Test
    @DisplayName("register() refuses a blank specialty and never touches the port")
    void refusesBlankSpecialty() {
        assertThatThrownBy(() -> service.register(CALLER, new DoctorProfileRequestDto("Dr. Nusrat", " ")))
                .isInstanceOf(AppException.class)
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.FIELD_INVALID));

        verify(port, never()).create(any());
    }

    @Test
    @DisplayName("listDirectory() treats a blank specialty as no filter and returns the total")
    void listsDirectory() {
        Doctor doctor = Doctor.register("user-d", "Dr. Nusrat", "Cardiology");
        Pageable pageable = PageRequest.of(0, 20);
        when(port.findLivePage(null, pageable)).thenReturn(new PageImpl<>(List.of(doctor), pageable, 41));

        Page<DoctorSummaryDto> page = service.listDirectory("  ", pageable);

        assertThat(page.getContent()).extracting(DoctorSummaryDto::id).containsExactly(doctor.getId());
        assertThat(page.getTotalElements()).isEqualTo(41L);
    }

    @Test
    @DisplayName("listDirectory() narrows by a given specialty, stripped")
    void listsBySpecialty() {
        Pageable pageable = PageRequest.of(0, 20);
        when(port.findLivePage("Cardiology", pageable)).thenReturn(new PageImpl<>(List.of(), pageable, 0));

        assertThat(service.listDirectory(" Cardiology ", pageable).getTotalElements()).isZero();
    }

    @Test
    @DisplayName("getFromDirectory() is DOCTOR_NOT_FOUND for an unknown id")
    void unknownDoctor() {
        UUID id = UUID.fromString("00000000-0000-7000-8000-000000000002");
        when(port.findLiveById(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getFromDirectory(id))
                .isInstanceOf(AppException.class)
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.DOCTOR_NOT_FOUND));
    }

    @Test
    @DisplayName("deleteOwn() is DOCTOR_NOT_FOUND when the caller has no profile")
    void deleteWithoutProfile() {
        when(port.findLiveByUserId("user-d")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.deleteOwn(CALLER))
                .isInstanceOf(AppException.class)
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.DOCTOR_NOT_FOUND));
        verify(port, never()).softDelete(any(), any());
    }

    @Test
    @DisplayName("deleteOwn() soft-deletes the caller's own profile at the Clock's now")
    void deletesOwn() {
        Doctor doctor = Doctor.register("user-d", "Dr. Nusrat", "Cardiology");
        when(port.findLiveByUserId("user-d")).thenReturn(Optional.of(doctor));

        service.deleteOwn(CALLER);

        verify(port).softDelete(doctor.getId(), NOW);
    }

    @Test
    @DisplayName("findByIdentity() and findLive() answer a live doctor's id, and DOCTOR_NOT_FOUND otherwise")
    void references() {
        Doctor doctor = Doctor.register("user-d", "Dr. Nusrat", "Cardiology");
        when(port.findLiveByUserId("user-d")).thenReturn(Optional.of(doctor));
        when(port.findLiveById(doctor.getId())).thenReturn(Optional.of(doctor));
        when(port.findLiveByUserId("nobody")).thenReturn(Optional.empty());

        assertThat(service.findByIdentity("user-d").id()).isEqualTo(doctor.getId());
        assertThat(service.findLive(doctor.getId()).id()).isEqualTo(doctor.getId());
        assertThatThrownBy(() -> service.findByIdentity("nobody"))
                .satisfies(e -> assertThat(codeOf(e)).isEqualTo(ErrorCode.DOCTOR_NOT_FOUND));
    }
}
