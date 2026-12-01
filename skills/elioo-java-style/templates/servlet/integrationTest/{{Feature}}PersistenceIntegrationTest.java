package {{root}}.integration.{{feature}};

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.Map;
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
import {{root}}.{{feature}}.adapter.out.persistence.repository.{{Feature}}JdbcRepository;
import {{root}}.{{feature}}.application.port.out.{{Feature}}PersistencePort;
import {{root}}.{{feature}}.domain.{{Feature}};
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * The adapter against real Postgres: a constraint violation becomes CONFLICT, and the adapter
 * logs the constraint's name, never the row's values or the driver's exception (GUIDE §9, accepted: P17).
 * The owned repository reads and writes a row only for its owner (accepted: P21).
 */
@DisplayName("{{Feature}} persistence against real Postgres")
class {{Feature}}PersistenceIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private {{Feature}}PersistencePort port;

    @Autowired
    private {{Feature}}JdbcRepository repository;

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

        assertThatThrownBy(() -> port.create(orphan))
                .isInstanceOf(AppException.class)
                .satisfies(e -> {
                    assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.CONFLICT);
                    assertThat(e.getCause()).as("the driver's exception, which carries the row's values, is not kept").isNull();
                });

        assertThat(logged.list).as("adapter log lines").isNotEmpty();
        assertThat(logged.list).anySatisfy(event ->
                assertThat(event.getFormattedMessage()).contains("{{table}}_{{owner_table}}_id_fkey"));
        assertThat(logged.list).allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).as("the driver's detail, Key (column)=(value)").doesNotContain("Key (");
            assertThat(event.getThrowableProxy()).as("no driver exception logged").isNull();
        });
    }

    /** FILL: insert the owning {{owner}} row the way the {{owner}} slice stores it; return its id. */
    private UUID given{{Owner}}(String identity) {
        UUID id = UUID.randomUUID();
        jdbcClient.sql("INSERT INTO {{schema}}.{{owner_table}} (id, identity) VALUES (:id, :identity)")
                .param("id", id)
                .param("identity", identity)
                .update();
        return id;
    }

    private {{Feature}} stored(UUID {{ownerCamel}}Id) {
        return port.create({{Feature}}.create({{ownerCamel}}Id, {{Feature}}Type.EXAMPLE, new BigDecimal("120")));
    }

    @Test
    @DisplayName("a row is read by id only together with its owner: another owner reads nothing (accepted: P21)")
    void readByIdNeedsTheOwner() {
        UUID owner = given{{Owner}}("user-a");
        UUID other = given{{Owner}}("user-b");
        {{Feature}} saved = stored(owner);

        assertThat(repository.findLiveByIdAndOwner(saved.getId(), owner))
                .hasValueSatisfying(entity -> assertThat(entity.getId()).isEqualTo(saved.getId()));
        assertThat(repository.findLiveByIdAndOwner(saved.getId(), other)).isEmpty();
    }

    @Test
    @DisplayName("another owner's update is NOT_FOUND and changes nothing (accepted: P21)")
    void updateByAnotherOwnerIsNotFound() {
        UUID owner = given{{Owner}}("user-a");
        UUID other = given{{Owner}}("user-b");
        {{Feature}} saved = stored(owner);

        assertThatThrownBy(() -> repository.updateOwned(saved.getId(), other, Map.of("value", new BigDecimal("1"))))
                .isInstanceOf(AppException.class)
                .satisfies(e -> assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
        assertThat(repository.findLiveByIdAndOwner(saved.getId(), owner))
                .hasValueSatisfying(entity -> assertThat(entity.getValue()).isEqualByComparingTo("120"));
    }

    @Test
    @DisplayName("an update cannot move a row to another owner: the owner column is refused (accepted: P21)")
    void updateCannotChangeTheOwner() {
        UUID owner = given{{Owner}}("user-a");
        UUID other = given{{Owner}}("user-b");
        {{Feature}} saved = stored(owner);

        assertThatThrownBy(() -> repository.updateOwned(saved.getId(), owner, Map.of("{{ownerCamel}}Id", other)))
                .isInstanceOf(AppException.class)
                .satisfies(e -> assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID));
    }
}
