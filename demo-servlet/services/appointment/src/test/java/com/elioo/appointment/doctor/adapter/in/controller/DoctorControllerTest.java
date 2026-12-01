package com.elioo.appointment.doctor.adapter.in.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import com.elioo.appointment.core.adapter.in.web.GlobalExceptionHandler;
import com.elioo.appointment.core.config.ClockConfig;
import com.elioo.appointment.core.config.LoggingConfig;
import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.security.CallerWebConfig;
import com.elioo.appointment.core.security.SecurityConfig;
import com.elioo.appointment.core.security.SecurityErrorWriter;
import com.elioo.appointment.doctor.application.port.in.DoctorUseCase;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorResponseDto;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorSummaryDto;

/** HTTP binding with the real security chain and error handler; the use case is mocked (GUIDE §6, §11). */
@WebMvcTest(controllers = {DoctorController.class, DoctorDirectoryController.class},
        properties = "spring.security.oauth2.resourceserver.jwt.audiences=elioo-test")
@Import({SecurityConfig.class, SecurityErrorWriter.class, CallerWebConfig.class, GlobalExceptionHandler.class,
        ClockConfig.class, LoggingConfig.class})
@DisplayName("DoctorController and DoctorDirectoryController")
class DoctorControllerTest {

    private static final UUID ID = UUID.fromString("00000000-0000-7000-8000-000000000002");
    private static final String DIRECTORY = "/api/v1/appointment/patient/doctors";

    @Autowired
    private MockMvcTester mvc;

    @MockitoBean
    private DoctorUseCase useCase;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    private static RequestPostProcessor as(String role) {
        return jwt().jwt(token -> token.subject("user-x")).authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    @Test
    @DisplayName("POST /doctor/me answers 201 for a doctor's token")
    void registers() {
        when(useCase.register(any(Caller.class), any()))
                .thenReturn(new DoctorResponseDto(ID, "Dr. Nusrat", "Cardiology", null, null));

        MvcTestResult result = mvc.post().uri("/api/v1/appointment/doctor/me").with(as("DOCTOR"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        { "fullName": "Dr. Nusrat", "specialty": "Cardiology" }
                        """)
                .exchange();

        assertThat(result).hasStatus(HttpStatus.CREATED);
        assertThat(result).bodyJson().extractingPath("$.data.specialty").isEqualTo("Cardiology");
    }

    @Test
    @DisplayName("POST /doctor/me is 403 for a patient's token")
    void patientCannotRegisterAsDoctor() {
        MvcTestResult result = mvc.post().uri("/api/v1/appointment/doctor/me").with(as("PATIENT"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        { "fullName": "Dr. Nusrat", "specialty": "Cardiology" }
                        """)
                .exchange();

        assertThat(result).hasStatus(HttpStatus.FORBIDDEN);
        verify(useCase, never()).register(any(), any());
    }

    @Test
    @DisplayName("GET /patient/doctors answers one page with meta.pagination, for a patient's token")
    void directoryPage() {
        when(useCase.listDirectory(eq("Cardiology"), any(Pageable.class))).thenAnswer(call ->
                new PageImpl<>(List.of(new DoctorSummaryDto(ID, "Dr. Nusrat", "Cardiology")), call.getArgument(1), 3));

        MvcTestResult result = mvc.get().uri(DIRECTORY + "?specialty=Cardiology&size=2").with(as("PATIENT")).exchange();

        assertThat(result).hasStatus(HttpStatus.OK);
        assertThat(result).bodyJson()
                .hasPathSatisfying("$.data[0].id", value -> assertThat(value).isEqualTo(ID.toString()))
                .hasPathSatisfying("$.meta.pagination.totalPages", value -> assertThat(value).isEqualTo(2));
        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        verify(useCase).listDirectory(eq("Cardiology"), pageable.capture());
        assertThat(pageable.getValue().getPageNumber()).isZero();
        assertThat(pageable.getValue().getPageSize()).isEqualTo(2);
    }

    @Test
    @DisplayName("GET /patient/doctors with a page size over 100 is 400 and never reaches the use case")
    void pageTooLargeIs400() {
        MvcTestResult result = mvc.get().uri(DIRECTORY + "?size=101").with(as("PATIENT")).exchange();

        assertThat(result).hasStatus(HttpStatus.BAD_REQUEST);
        verify(useCase, never()).listDirectory(any(), any());
    }
}
