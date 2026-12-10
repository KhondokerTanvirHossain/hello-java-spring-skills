package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;

/** The file source (R2): the same records as the topic, read once from a JSON array, for tests and local runs. */
@DisplayName("FileTenantSource")
class FileTenantSourceTest {

    private static ByteArrayResource array(String json) {
        return new ByteArrayResource(json.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("reads every record in the array and the directory is caught up")
    void readsAllAndCatchesUp() {
        TenantDirectory directory = new TenantDirectory();
        String json = "[" + TenantRecordTest.example("tenant-active") + "," + TenantRecordTest.example("tenant-removed") + "]";
        FileTenantSource source = new FileTenantSource(array(json), directory);
        assertThat(directory.caughtUp()).isFalse();

        source.start();

        assertThat(directory.all()).extracting(TenantRecord::id).containsExactlyInAnyOrder("alpha", "north-clinic");
        assertThat(directory.caughtUp()).isTrue();
        assertThat(source.isRunning()).isTrue();
        source.stop();
        assertThat(source.isRunning()).isFalse();
    }

    @Test
    @DisplayName("a file that is not an array fails the start and leaves the directory not caught up")
    void notAnArrayFailsTheStart() {
        TenantDirectory directory = new TenantDirectory();
        FileTenantSource source = new FileTenantSource(array("{\"id\": \"alpha\"}"), directory);

        assertThatThrownBy(source::start).isInstanceOf(IllegalStateException.class);
        assertThat(directory.caughtUp()).isFalse();
    }
}
