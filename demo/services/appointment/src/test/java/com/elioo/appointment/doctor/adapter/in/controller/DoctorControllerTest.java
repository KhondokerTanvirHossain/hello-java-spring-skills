package com.elioo.appointment.doctor.adapter.in.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockJwt;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webflux.test.autoconfigure.WebFluxTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

import com.elioo.appointment.core.adapter.in.web.GlobalExceptionHandler;
import com.elioo.appointment.core.config.ClockConfig;
import com.elioo.appointment.core.config.LoggingConfig;
import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.security.CallerWebConfig;
import com.elioo.appointment.core.security.SecurityConfig;
import com.elioo.appointment.core.security.SecurityErrorWriter;
import com.elioo.appointment.doctor.application.port.in.DoctorUseCase;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorPageDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorResponseDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorSummaryDto;

import reactor.core.publisher.Mono;

/** Both doctor controllers with the real security chain: the profile and the directory (GUIDE §6, §11). */
@WebFluxTest(controllers = {DoctorController.class, DoctorDirectoryController.class},
        properties = "spring.security.oauth2.resourceserver.jwt.audiences=elioo-test")
@Import({SecurityConfig.class, SecurityErrorWriter.class, CallerWebConfig.class, GlobalExceptionHandler.class,
        ClockConfig.class, LoggingConfig.class})
@DisplayName("DoctorController and DoctorDirectoryController")
class DoctorControllerTest {

    private static final UUID ID = UUID.fromString("00000000-0000-7000-8000-000000000002");

    @Autowired
    private WebTestClient webTestClient;

    @MockitoBean
    private DoctorUseCase useCase;

    @MockitoBean
    private ReactiveJwtDecoder jwtDecoder;

    private WebTestClient as(String role) {
        return webTestClient.mutateWith(mockJwt().jwt(jwt -> jwt.subject("user-x"))
                .authorities(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    @Test
    @DisplayName("POST /doctor/me answers 201 for a doctor's token")
    void registers() {
        when(useCase.register(any(Caller.class), any()))
                .thenReturn(Mono.just(new DoctorResponseDto(ID, "Dr. Nusrat", "Cardiology", null, null)));

        as("DOCTOR").post().uri("/api/v1/appointment/doctor/me")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        { "fullName": "Dr. Nusrat", "specialty": "Cardiology" }
                        """)
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.data.specialty").isEqualTo("Cardiology");
    }

    @Test
    @DisplayName("POST /doctor/me is 403 for a patient's token")
    void patientCannotRegisterAsDoctor() {
        as("PATIENT").post().uri("/api/v1/appointment/doctor/me")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        { "fullName": "Dr. Nusrat", "specialty": "Cardiology" }
                        """)
                .exchange()
                .expectStatus().isForbidden();

        verify(useCase, never()).register(any(), any());
    }

    @Test
    @DisplayName("GET /patient/doctors answers one page with meta.pagination, for a patient's token")
    void directoryPage() {
        when(useCase.listDirectory(eq("Cardiology"), eq(0), eq(2)))
                .thenReturn(Mono.just(new DoctorPageDto(List.of(new DoctorSummaryDto(ID, "Dr. Nusrat", "Cardiology")), 3)));

        as("PATIENT").get().uri("/api/v1/appointment/patient/doctors?specialty=Cardiology&size=2")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data[0].id").isEqualTo(ID.toString())
                .jsonPath("$.meta.pagination.totalPages").isEqualTo(2);
    }
}
