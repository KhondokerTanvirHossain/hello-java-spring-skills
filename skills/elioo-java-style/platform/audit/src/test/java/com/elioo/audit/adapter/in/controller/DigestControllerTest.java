package com.elioo.audit.adapter.in.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.elioo.audit.console.ConsoleAuditor;
import com.elioo.audit.digest.DigestDestination;
import com.elioo.audit.digest.DigestJob;
import com.elioo.audit.digest.HeadDigest;

@DisplayName("DigestController")
class DigestControllerTest {

    private static final String NAME = "audit-heads-20261206T100000Z.json";
    private static final TestingAuthenticationToken AUDITOR = new TestingAuthenticationToken("auditor-1", "n/a");

    private final ConsoleAuditor auditor = mock(ConsoleAuditor.class);
    private final DigestDestination destination = mock(DigestDestination.class);
    private final DigestJob job = mock(DigestJob.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        when(destination.latestNames(DigestController.LISTED)).thenReturn(List.of(NAME));
        mvc = standaloneSetup(new DigestController(auditor, destination, job))
                .setViewResolvers((name, locale) -> (model, request, response) -> response.getWriter().write(name))
                .build();
    }

    @Test
    @DisplayName("a digest already written this second is a 409 with a message and the list, not a 500")
    void sameSecondIsAConflict() throws Exception {
        when(job.run()).thenThrow(new IllegalStateException("digest " + NAME + " is already written"));

        MvcResult result = mvc.perform(post("/digests").principal(AUDITOR)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        assertThat(result.getModelAndView().getViewName()).isEqualTo("digests");
        assertThat(result.getModelAndView().getModel()).containsEntry("error", DigestController.ALREADY_WRITTEN)
                .containsEntry("names", List.of(NAME));
        verify(auditor).record(eq(ConsoleAuditor.Action.DIGEST_WRITE), eq("auditor-1"), any(), eq(null), eq(Map.of()));
    }

    @Test
    @DisplayName("a digest written redirects to the list with its name")
    void writtenRedirects() throws Exception {
        when(job.run()).thenReturn(new HeadDigest(Instant.parse("2026-12-06T10:00:00Z"), List.of(), "sig"));

        MvcResult result = mvc.perform(post("/digests").principal(AUDITOR)).andReturn();

        assertThat(result.getModelAndView().getViewName()).isEqualTo("redirect:/digests");
        assertThat(result.getFlashMap().get("message")).isEqualTo("Digest " + NAME + " written.");
    }

    @Test
    @DisplayName("a name that is no digest's is 404, is never read, and is not a console row")
    void onlyDigestNamesAreServed() throws Exception {
        for (String name : List.of("passwd.json", "audit-heads-2026.json", "..", "audit-heads-20261206T100000Z.json.bak",
                "x..audit-heads-20261206T100000Z.json")) {
            MvcResult result = mvc.perform(get("/digests/{name}", name).principal(AUDITOR)).andReturn();

            assertThat(result.getResponse().getStatus()).as(name).isEqualTo(404);
        }
        verify(destination, never()).read(any());
        verify(auditor, never()).record(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("a digest is recorded before it is read, then served as a download")
    void downloadIsRecordedThenServed() throws Exception {
        when(destination.read(NAME)).thenReturn(Optional.of("{\"signature\":\"s\"}".getBytes()));

        MvcResult result = mvc.perform(get("/digests/{name}", NAME).principal(AUDITOR)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getContentAsString()).isEqualTo("{\"signature\":\"s\"}");
        assertThat(result.getResponse().getHeader("Content-Disposition")).contains("attachment").contains(NAME);
        verify(auditor).record(eq(ConsoleAuditor.Action.DIGEST_DOWNLOAD), eq("auditor-1"), any(), eq(null),
                eq(Map.of("name", NAME)));
    }
}
