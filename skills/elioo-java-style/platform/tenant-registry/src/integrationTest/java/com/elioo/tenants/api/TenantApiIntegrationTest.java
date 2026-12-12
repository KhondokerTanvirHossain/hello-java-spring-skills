package com.elioo.tenants.api;

import static com.elioo.tenants.tenant.TenantFixtures.request;
import static com.elioo.tenants.tenant.TenantFixtures.slug;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import com.elioo.tenants.core.util.exception.AppException;
import com.elioo.tenants.core.validation.ErrorCode;
import com.elioo.tenants.identity.OverlayResult;
import com.elioo.tenants.lifecycle.Process;
import com.elioo.tenants.lifecycle.Processes;
import com.elioo.tenants.lifecycle.StepFailedException;
import com.elioo.tenants.lifecycle.StepRow;
import com.elioo.tenants.lifecycle.StepState;
import com.elioo.tenants.lifecycle.StepStore;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantChange;
import com.elioo.tenants.tenant.TenantFixtures;
import com.elioo.tenants.tenant.TenantHistory;
import com.elioo.tenants.tenant.TenantHistory.HistoryRow;
import com.elioo.tenants.tenant.TenantStatus;
import com.elioo.tenants.tenant.TenantStore;

@DisplayName("Tenant API")
class TenantApiIntegrationTest extends ApiTestBase {

    @Autowired
    private TenantStore store;
    @Autowired
    private StepStore steps;
    @Autowired
    private TenantHistory history;
    @Autowired
    private TenantChange change;

    private ResultActions send(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request,
            RequestPostProcessor who, String body) throws Exception {
        var builder = request.with(who);
        if (body != null) {
            builder = builder.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mvc.perform(builder);
    }

    private String create(String id) throws Exception {
        send(post("/api/tenants"), admin("alice"), mapper.writeValueAsString(request(id))).andExpect(status().isCreated());
        return id;
    }

    /** What the engine would have done: the provisioning steps are done, the tenant is active. */
    private String activeTenant() throws Exception {
        String id = create(slug());
        jdbc.sql("UPDATE registry.tenant SET status = 'active', realm = :realm WHERE id = :id")
                .param("realm", "t-" + id).param("id", id).update();
        jdbc.sql("UPDATE registry.tenant_step SET state = 'done', finished_at = now() WHERE tenant_id = :id")
                .param("id", id).update();
        return id;
    }

    private void setStep(String id, String step, String state) {
        jdbc.sql("UPDATE registry.tenant_step SET state = :state, error = CASE WHEN :state = 'failed' THEN 'boom' END"
                + " WHERE tenant_id = :id AND step = :step").param("state", state).param("id", id).param("step", step).update();
    }

    private List<String> outboxTypes(String id) {
        return jdbc.sql("SELECT headers->>'ce_type' FROM registry.outbox_event WHERE event_key = :id ORDER BY seq")
                .param("id", id).query(String.class).list();
    }

    private String lastPayloadField(String id, String field) {
        return jdbc.sql("SELECT payload->>:field FROM registry.outbox_event WHERE event_key = :id ORDER BY seq DESC LIMIT 1")
                .param("field", field).param("id", id).query(String.class).single();
    }

    private List<StepState> states(String id, Process process) {
        return steps.of(id).stream().filter(row -> row.process() == process).map(StepRow::state).toList();
    }

    @Test
    @DisplayName("create answers 201 with Location, the tenant is provisioning with 6 pending steps, and nothing is published")
    void createAnswers201WithLocationAndStartsProvisioning() throws Exception {
        String id = slug();

        send(post("/api/tenants"), admin("alice"), mapper.writeValueAsString(request(id)))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", endsWith("/api/tenants/" + id)))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.id").value(id))
                .andExpect(jsonPath("$.data.status").value("provisioning"))
                .andExpect(jsonPath("$.data.hosts[0]").value(id + ".example.org"))
                .andExpect(jsonPath("$.data.createdAt").exists());

        assertThat(store.get(id).status()).isEqualTo(TenantStatus.PROVISIONING);
        assertThat(steps.of(id)).hasSize(6).allMatch(row -> row.process() == Process.PROVISION && row.state() == StepState.PENDING);
        assertThat(steps.of(id)).extracting(StepRow::step).containsExactlyElementsOf(Processes.PROVISION);
        assertThat(outboxTypes(id)).isEmpty();
    }

    @Test
    @DisplayName("a bad request is 400 naming the fields, never a value, and writes nothing")
    void badRequestIsFourHundredNamingFieldsAndWritesNothing() throws Exception {
        String body = "{\"id\":\"a--b\",\"name\":\"\",\"modes\":[]}";

        send(post("/api/tenants"), admin("alice"), body).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("FIELD_INVALID"))
                .andExpect(jsonPath("$.error.detail").value(containsString("id:")))
                .andExpect(jsonPath("$.error.detail").value(containsString("name:")))
                .andExpect(jsonPath("$.error.detail").value(containsString("modes:")))
                .andExpect(jsonPath("$.error.detail").value(not(containsString("a--b"))));
        send(post("/api/tenants"), admin("alice"), "{not json").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("REQUEST_INVALID"));

        assertThat(store.find("a--b")).isEmpty();
        assertThat(jdbc.sql("SELECT count(*) FROM registry.tenant_history WHERE tenant_id = 'a--b'").query(Integer.class).single())
                .isZero();
    }

    @Test
    @DisplayName("an id that exists is 409, and the first tenant is untouched")
    void existingIdIs409() throws Exception {
        String id = create(slug());
        long version = store.get(id).version();

        send(post("/api/tenants"), admin("alice"), mapper.writeValueAsString(request(id)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("CONFLICT"));

        assertThat(store.get(id).version()).isEqualTo(version);
        assertThat(steps.of(id)).hasSize(6);
        assertThat(history.of(id)).hasSize(1);
    }

    @Test
    @DisplayName("TenantChange.create refuses a slug the database check would admit (a--b), and writes nothing")
    void tenantChangeRefusesAnInvalidSlug() {
        Tenant good = TenantFixtures.tenant(slug());
        Tenant bad = new Tenant("a--b", good.name(), good.modes(), good.identity(), List.of(), good.placements(),
                good.status(), null, good.plan(), good.offboarding(), good.limits(), good.firstAdmin(), good.apiClient(),
                good.createdAt(), good.updatedAt(), null, null, null, 0);

        assertThatThrownBy(() -> change.create(bad, "alice")).isInstanceOfSatisfying(AppException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID));

        assertThat(store.find("a--b")).isEmpty();
    }

    @Test
    @DisplayName("suspend publishes suspended with the reason in the record, and the reason is required")
    void suspendPublishesSuspendedWithReason() throws Exception {
        String id = activeTenant();

        send(post("/api/tenants/" + id + "/suspend"), admin("bob"), "{\"reason\":\"unpaid invoice\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("suspended"))
                .andExpect(jsonPath("$.data.statusReason").value("unpaid invoice"));

        assertThat(store.get(id).statusReason()).isEqualTo("unpaid invoice");
        assertThat(outboxTypes(id)).containsExactly("platform.tenant.suspended");
        assertThat(lastPayloadField(id, "status")).isEqualTo("suspended");
        send(post("/api/tenants/" + id + "/suspend"), admin("bob"), "{\"reason\":\"\"}").andExpect(status().isBadRequest());
        send(post("/api/tenants/" + id + "/suspend"), admin("bob"), "{\"reason\":\"" + "x".repeat(501) + "\"}")
                .andExpect(status().isBadRequest());
        send(post("/api/tenants/" + id + "/suspend"), admin("bob"), "{\"reason\":\"again\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.detail").value("tenant " + id + " is suspended"));
    }

    @Test
    @DisplayName("resume publishes active and clears the reason")
    void resumePublishesActive() throws Exception {
        String id = activeTenant();
        send(post("/api/tenants/" + id + "/suspend"), admin("bob"), "{\"reason\":\"audit\"}").andExpect(status().isOk());

        send(post("/api/tenants/" + id + "/resume"), admin("carol"), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("active")).andExpect(jsonPath("$.data.statusReason").doesNotExist());

        assertThat(outboxTypes(id)).containsExactly("platform.tenant.suspended", "platform.tenant.active");
        assertThat(store.get(id).statusReason()).isNull();
        send(post("/api/tenants/" + id + "/resume"), admin("carol"), null).andExpect(status().isConflict());
    }

    @Test
    @DisplayName("a provisioning tenant cannot be suspended, nor resumed: 409 naming its status")
    void suspendOfProvisioningTenantIs409() throws Exception {
        String id = create(slug());

        send(post("/api/tenants/" + id + "/suspend"), admin("bob"), "{\"reason\":\"no\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.detail").value("tenant " + id + " is provisioning"));
        send(post("/api/tenants/" + id + "/resume"), admin("bob"), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.detail").value("tenant " + id + " is provisioning"));

        assertThat(store.get(id).status()).isEqualTo(TenantStatus.PROVISIONING);
        assertThat(outboxTypes(id)).isEmpty();
        send(post("/api/tenants/" + slug() + "/suspend"), admin("bob"), "{\"reason\":\"no\"}").andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("offboarding an active tenant publishes offboarding and starts the offboard process")
    void offboardFromActiveStartsTheOffboardProcess() throws Exception {
        String id = activeTenant();

        send(post("/api/tenants/" + id + "/offboard"), admin("bob"), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("offboarding"));

        assertThat(store.get(id).offboardingStartedAt()).isNotNull();
        assertThat(states(id, Process.OFFBOARD)).hasSize(Processes.OFFBOARD.size()).containsOnly(StepState.PENDING);
        assertThat(steps.of(id).stream().filter(row -> row.process() == Process.OFFBOARD).map(StepRow::step).toList())
                .containsExactlyElementsOf(Processes.OFFBOARD);
        assertThat(outboxTypes(id)).containsExactly("platform.tenant.offboarding");
        send(post("/api/tenants/" + id + "/offboard"), admin("bob"), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.detail").value("tenant " + id + " is offboarding"));
        assertThat(states(id, Process.OFFBOARD)).hasSize(Processes.OFFBOARD.size());
    }

    @Test
    @DisplayName("offboarding a provisioning tenant skips its open provisioning steps, so the offboard process is the open one")
    void offboardingAProvisioningTenantSupersedesItsProvisioning() throws Exception {
        String id = create(slug());
        setStep(id, "identity", "done");
        setStep(id, "database", "failed");
        setStep(id, "migrate", "waiting");

        send(post("/api/tenants/" + id + "/offboard"), admin("bob"), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("offboarding"));

        assertThat(states(id, Process.PROVISION)).containsExactly(StepState.DONE, StepState.SKIPPED, StepState.SKIPPED,
                StepState.SKIPPED, StepState.SKIPPED, StepState.SKIPPED);
        StepRow skipped = steps.of(id).stream().filter(row -> row.step().equals("database")).findFirst().orElseThrow();
        assertThat(skipped.detail().get("reason").asString()).isEqualTo("superseded by offboarding");
        assertThat(skipped.error()).isNull();
        assertThat(steps.current(id, Process.PROVISION)).isEmpty();
        assertThat(steps.current(id, Process.OFFBOARD)).get().extracting(StepRow::step).isEqualTo("export");
        assertThat(states(id, Process.OFFBOARD)).hasSize(Processes.OFFBOARD.size()).containsOnly(StepState.PENDING);
        assertThat(steps.openTenants()).contains(id);
    }

    @Test
    @DisplayName("offboarding while a provisioning step runs is 409 and changes nothing")
    void offboardWhileAStepRunsIs409() throws Exception {
        String id = create(slug());
        setStep(id, "identity", "running");

        send(post("/api/tenants/" + id + "/offboard"), admin("bob"), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("CONFLICT"));

        assertThat(store.get(id).status()).isEqualTo(TenantStatus.PROVISIONING);
        assertThat(store.get(id).offboardingStartedAt()).isNull();
        assertThat(states(id, Process.PROVISION)).containsExactly(StepState.RUNNING, StepState.PENDING, StepState.PENDING,
                StepState.PENDING, StepState.PENDING, StepState.PENDING);
        assertThat(states(id, Process.OFFBOARD)).isEmpty();
        assertThat(outboxTypes(id)).isEmpty();
    }

    @Test
    @DisplayName("retry with no failed step is 409; an unknown tenant is 404")
    void retryWithoutFailedStepIs409() throws Exception {
        String id = create(slug());

        send(post("/api/tenants/" + id + "/retry"), admin("bob"), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("CONFLICT"));
        send(post("/api/tenants/" + slug() + "/retry"), admin("bob"), null).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("retry puts the failed step back to pending, keeps its attempt, and is in the history")
    void retryPutsTheFailedStepBackToPending() throws Exception {
        String id = create(slug());
        setStep(id, "identity", "done");
        setStep(id, "database", "failed");

        send(post("/api/tenants/" + id + "/retry"), admin("bob"), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenant.id").value(id))
                .andExpect(jsonPath("$.data.steps[1].step").value("database"))
                .andExpect(jsonPath("$.data.steps[1].state").value("pending"));

        assertThat(states(id, Process.PROVISION).get(1)).isEqualTo(StepState.PENDING);
        assertThat(history.of(id)).extracting(HistoryRow::action).containsExactly("created", "retried");
    }

    @Test
    @DisplayName("a placement moves only while the tenant is suspended, to a known database of a known context")
    void moveOnlyWhenSuspended() throws Exception {
        String id = activeTenant();
        String body = "{\"database\":\"second\"}";

        send(put("/api/tenants/" + id + "/placements/clinic"), admin("bob"), body).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.detail").value("tenant " + id + " is active"));
        send(post("/api/tenants/" + id + "/suspend"), admin("bob"), "{\"reason\":\"move\"}").andExpect(status().isOk());

        send(put("/api/tenants/" + id + "/placements/clinic"), admin("bob"), body).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.placements.clinic.database").value("second"))
                .andExpect(jsonPath("$.data.placements.clinic.schema").value(store.get(id).placements().get("clinic").schema()));

        assertThat(store.get(id).placements().get("clinic").database()).isEqualTo("second");
        assertThat(outboxTypes(id)).containsExactly("platform.tenant.suspended", "platform.tenant.suspended");
        send(put("/api/tenants/" + id + "/placements/clinic"), admin("bob"), "{\"database\":\"nowhere\"}")
                .andExpect(status().isBadRequest());
        send(put("/api/tenants/" + id + "/placements/nothing"), admin("bob"), body).andExpect(status().isBadRequest());
        send(put("/api/tenants/" + id + "/placements/clinic"), admin("bob"), "{}").andExpect(status().isBadRequest());
        assertThat(store.get(id).placements().get("clinic").database()).isEqualTo("second");
    }

    @Test
    @DisplayName("a patch changes the plain fields and the hosts, publishes, and bumps the version")
    void patchChangesFieldsPublishesAndBumpsTheVersion() throws Exception {
        String id = activeTenant();
        String other = activeTenant();
        long version = store.get(id).version();
        String body = "{\"name\":\"New name\",\"plan\":\"gold\",\"requestsPerSecond\":10,\"addHosts\":[\"Portal-" + id
                + ".Example.org.\"],\"offboarding\":{\"graceDays\":30}}";

        send(patch("/api/tenants/" + id), admin("bob"), body).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.name").value("New name")).andExpect(jsonPath("$.data.plan").value("gold"))
                .andExpect(jsonPath("$.data.limits.requestsPerSecond").value(10))
                .andExpect(jsonPath("$.data.offboarding.graceDays").value(30))
                .andExpect(jsonPath("$.data.offboarding.exportRequired").value(true))
                .andExpect(jsonPath("$.data.hosts[1]").value("portal-" + id + ".example.org"));

        assertThat(store.get(id).version()).isEqualTo(version + 1);
        assertThat(outboxTypes(id)).containsExactly("platform.tenant.active");
        assertThat(lastPayloadField(id, "plan")).isEqualTo("gold");

        send(patch("/api/tenants/" + id), admin("bob"), "{\"removeHosts\":[\"PORTAL-" + id + ".example.org\"]}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.hosts.length()").value(1));
        send(patch("/api/tenants/" + id), admin("bob"), "{\"removeHosts\":[\"" + id + ".example.org\"]}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("FIELD_INVALID"));
        send(patch("/api/tenants/" + id), admin("bob"), "{\"addHosts\":[\"" + other + ".example.org\"]}")
                .andExpect(status().isConflict());
        send(patch("/api/tenants/" + id), admin("bob"), "{\"requestsPerSecond\":0,\"plan\":\"" + "p".repeat(101) + "\"}")
                .andExpect(status().isBadRequest());
        send(patch("/api/tenants/" + slug()), admin("bob"), "{\"name\":\"x\"}").andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("a provisioning tenant's patch is stored and publishes nothing: the migrate step publishes first")
    void patchOfAProvisioningTenantPublishesNothing() throws Exception {
        String id = create(slug());

        send(patch("/api/tenants/" + id), admin("bob"), "{\"name\":\"Renamed\"}").andExpect(status().isOk());

        assertThat(store.get(id).name()).isEqualTo("Renamed");
        assertThat(outboxTypes(id)).isEmpty();
    }

    @Test
    @DisplayName("once offboarding, the policy cannot be changed (409); other fields still can")
    void patchAfterOffboardingCannotChangeThePolicy() throws Exception {
        String id = activeTenant();
        send(post("/api/tenants/" + id + "/offboard"), admin("bob"), null).andExpect(status().isOk());

        send(patch("/api/tenants/" + id), admin("bob"), "{\"offboarding\":{\"graceDays\":1}}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.detail").value("tenant " + id + " is offboarding"));

        assertThat(store.get(id).offboarding().graceDays()).isEqualTo(90);
        send(patch("/api/tenants/" + id), admin("bob"), "{\"name\":\"Leaving\"}").andExpect(status().isOk());
        assertThat(store.get(id).name()).isEqualTo("Leaving");
    }

    @Test
    @DisplayName("a removed tenant cannot be changed at all")
    void removedTenantCannotBePatched() throws Exception {
        String id = activeTenant();
        jdbc.sql("UPDATE registry.tenant SET status = 'removed' WHERE id = :id").param("id", id).update();

        send(patch("/api/tenants/" + id), admin("bob"), "{\"name\":\"Back\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.detail").value("tenant " + id + " is removed"));
    }

    @Test
    @DisplayName("republish writes the removed tenants as proof too, and the provisioning ones only once their database step is done")
    void republishIncludesRemovedTenants() throws Exception {
        String active = activeTenant();
        String provisioning = create(slug());
        String provisioned = create(slug());
        setStep(provisioned, "database", "done");
        String removed = activeTenant();
        jdbc.sql("UPDATE registry.tenant SET status = 'removed' WHERE id = :id").param("id", removed).update();
        int expected = jdbc.sql("SELECT count(*) FROM registry.tenant t WHERE t.status <> 'provisioning'"
                + " OR (t.status = 'provisioning' AND EXISTS (SELECT 1 FROM registry.tenant_step s WHERE s.tenant_id = t.id"
                + " AND s.process = 'provision' AND s.step = 'database' AND s.state = 'done'))").query(Integer.class).single();

        send(post("/api/tenants/republish"), admin("bob"), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.count").value(expected));

        assertThat(outboxTypes(active)).containsExactly("platform.tenant.active");
        // R2: a provisioning tenant is first published by the migrate step, after its schemas and roles exist.
        assertThat(outboxTypes(provisioning)).isEmpty();
        assertThat(outboxTypes(provisioned)).containsExactly("platform.tenant.provisioning");
        // A removed tenant is never tombstoned: its record is sent again as proof.
        assertThat(outboxTypes(removed)).containsExactly("platform.tenant.removed");
    }

    @Test
    @DisplayName("every change is in the history with who did it: the username, else the subject")
    void everyChangeIsInHistoryWithTheActor() throws Exception {
        String id = create(slug());
        jdbc.sql("UPDATE registry.tenant SET status = 'active' WHERE id = :id").param("id", id).update();
        jdbc.sql("UPDATE registry.tenant_step SET state = 'done' WHERE tenant_id = :id").param("id", id).update();

        send(patch("/api/tenants/" + id), admin("dave"), "{\"plan\":\"gold\"}").andExpect(status().isOk());
        send(post("/api/tenants/" + id + "/suspend"), admin("bob"), "{\"reason\":\"unpaid\"}").andExpect(status().isOk());
        send(put("/api/tenants/" + id + "/placements/clinic"), admin("erin"), "{\"database\":\"second\"}")
                .andExpect(status().isOk());
        send(post("/api/tenants/" + id + "/resume"), admin("carol"), null).andExpect(status().isOk());
        send(post("/api/tenants/" + id + "/offboard"), adminWithSubjectOnly("kc-subject-7"), null).andExpect(status().isOk());

        List<HistoryRow> rows = history.of(id);
        assertThat(rows).extracting(HistoryRow::action).containsExactly("created", "updated", "suspended",
                "placement-moved", "resumed", "offboarding-started");
        assertThat(rows).extracting(HistoryRow::actor).containsExactly("alice", "dave", "bob", "erin", "carol", "kc-subject-7");
        assertThat(rows.get(2).detail()).containsEntry("reason", "unpaid").containsEntry("from", "active")
                .containsEntry("to", "suspended");
        assertThat(rows.get(3).detail()).containsEntry("context", "clinic").containsEntry("database", "second");
        assertThat(rows.get(1).detail().toString()).doesNotContain("gold");
    }

    @Test
    @DisplayName("a tenant is shown with its steps, its exports and its history; the list filters by status")
    void getShowsTheRecordStepsExportsAndHistory() throws Exception {
        String id = create(slug());
        String active = activeTenant();

        send(get("/api/tenants/" + id), admin("bob"), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenant.id").value(id)).andExpect(jsonPath("$.data.tenant.status").value("provisioning"))
                .andExpect(jsonPath("$.data.status").value("provisioning"))
                .andExpect(jsonPath("$.data.steps.length()").value(6)).andExpect(jsonPath("$.data.steps[0].step").value("identity"))
                .andExpect(jsonPath("$.data.steps[0].process").value("provision"))
                .andExpect(jsonPath("$.data.exports").isEmpty())
                .andExpect(jsonPath("$.data.history.length()").value(1))
                .andExpect(jsonPath("$.data.history[0].action").value("created"))
                .andExpect(jsonPath("$.data.history[0].actor").value("alice"));
        send(get("/api/tenants/" + slug()), admin("bob"), null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));

        send(get("/api/tenants?status=active"), admin("bob"), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == '" + active + "')]").isNotEmpty())
                .andExpect(jsonPath("$.data[?(@.id == '" + id + "')]").isEmpty());
        send(get("/api/tenants"), admin("bob"), null).andExpect(jsonPath("$.data[?(@.id == '" + id + "')]").isNotEmpty());
        send(get("/api/tenants?status=nonsense"), admin("bob"), null).andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("a failed hosts sync still stores the hosts, says so in the answer and the history, and sending the hosts again recovers it")
    void failedHostsSyncIsToldAndRecoverable() throws Exception {
        String id = activeTenant();
        String host = "second-" + id + ".example.org";
        when(overlay.run(any())).thenThrow(new StepFailedException("overlay exited 1: FAIL overlay: cannot sign in"));

        send(patch("/api/tenants/" + id), admin("bob"), "{\"addHosts\":[\"" + host + "\"]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value(containsString("hosts stored; the identity provider was not updated: ")))
                .andExpect(jsonPath("$.message").value(containsString("cannot sign in")))
                .andExpect(jsonPath("$.data.hosts[1]").value(host));
        assertThat(history.of(id)).extracting(HistoryRow::action).contains("hosts-sync-failed").doesNotContain("hosts-synced");

        // The same hosts again: nothing changes in the record, but the failed sync is tried again.
        doReturn(new OverlayResult(3, List.of())).when(overlay).run(any());
        send(patch("/api/tenants/" + id), admin("bob"), "{\"addHosts\":[\"" + host + "\"]}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.message").value("Tenant changed"));
        assertThat(history.of(id)).extracting(HistoryRow::action).containsSubsequence("hosts-sync-failed", "updated", "hosts-synced");

        // Once it is recovered, a patch that leaves the hosts alone does not run the overlay.
        clearInvocations(overlay);
        send(patch("/api/tenants/" + id), admin("bob"), "{\"name\":\"Other name\"}").andExpect(status().isOk());
        verify(overlay, never()).run(any());
    }

    @Test
    @DisplayName("republish sends a removed tenant's record as it was: its updatedAt is the stored one, not moved")
    void republishedRemovedTenantKeepsItsUpdatedAt() throws Exception {
        String removed = activeTenant();
        // Removed a day ago: a republish that stamped the record with its own time would show.
        jdbc.sql("UPDATE registry.tenant SET status = 'removed', updated_at = now() - interval '1 day' WHERE id = :id")
                .param("id", removed).update();
        String updatedAt = store.get(removed).updatedAt().toString();

        send(post("/api/tenants/republish"), admin("bob"), null).andExpect(status().isOk());

        assertThat(outboxTypes(removed)).containsExactly("platform.tenant.removed");
        assertThat(lastPayloadField(removed, "updatedAt")).isEqualTo(updatedAt);
        assertThat(store.get(removed).updatedAt()).hasToString(updatedAt);
    }
}
