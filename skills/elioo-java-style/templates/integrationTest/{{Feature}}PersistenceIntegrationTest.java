package {{root}}.integration.{{feature}};

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;
import {{root}}.integration.AbstractIntegrationTest;
import {{root}}.{{feature}}.adapter.out.persistence.{{Feature}}PersistenceAdapter;
import {{root}}.{{feature}}.application.port.out.{{Feature}}PersistencePort;
import {{root}}.{{feature}}.domain.{{Feature}};
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import reactor.test.StepVerifier;

/**
 * The adapter against real Postgres: a constraint violation becomes CONFLICT, and the adapter
 * logs the constraint's name, never the row's values or the driver's exception (GUIDE §9, accepted: P17).
 */
@DisplayName("{{Feature}} persistence against real Postgres")
class {{Feature}}PersistenceIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private {{Feature}}PersistencePort port;

    private final Logger adapterLog = (Logger) LoggerFactory.getLogger({{Feature}}PersistenceAdapter.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    @BeforeEach
    void captureAdapterLog() {
        logged.start();
        adapterLog.addAppender(logged);
    }

    @AfterEach
    void releaseAdapterLog() {
        adapterLog.detachAppender(logged);
    }

    @Test
    @DisplayName("a row for a {{owner}} that does not exist is CONFLICT, and the error carries no value")
    void constraintViolationIsConflictWithoutValues() {
        UUID missing{{Owner}} = UUID.fromString("00000000-0000-7000-8000-00000000dead");
        {{Feature}} orphan = {{Feature}}.create(missing{{Owner}}, {{Feature}}Type.EXAMPLE, new BigDecimal("120"));

        StepVerifier.create(port.create(orphan))
                .expectErrorSatisfies(e -> {
                    assertThat(e).isInstanceOf(AppException.class);
                    assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.CONFLICT);
                    assertThat(e.getCause()).as("the driver's exception, which carries the row's values, is not kept").isNull();
                })
                .verify();

        assertThat(logged.list).as("adapter log lines").isNotEmpty();
        assertThat(logged.list).anySatisfy(event ->
                assertThat(event.getFormattedMessage()).contains("{{table}}_{{owner_table}}_id_fkey"));
        assertThat(logged.list).allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).as("the driver's detail, Key (column)=(value)").doesNotContain("Key (");
            assertThat(event.getThrowableProxy()).as("no driver exception logged").isNull();
        });
    }
}
