package {{root}}.{{feature}}.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;

/** The copy's rule at its exact boundaries, both directions (GUIDE §5, §11, §16). */
@DisplayName("{{Source}}View")
class {{Source}}ViewTest {

    private static final UUID ID = UUID.fromString("00000000-0000-7000-8000-0000000000aa");
    private static final UUID OWNER_ID = UUID.fromString("00000000-0000-7000-8000-000000000001");
    private static final String TYPE = "EXAMPLE";

    private static void refusedAsFieldInvalid(Executable create) {
        assertThatThrownBy(create::execute)
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(ErrorCode.FIELD_INVALID);
    }

    @Nested
    @DisplayName("create()")
    class Create {

        @Test
        @DisplayName("accepts version 1, the first version an entity has")
        void acceptsVersionOne() {
            {{Source}}View view = {{Source}}View.create(ID, 1, OWNER_ID, TYPE);

            assertThat(view.getId()).isEqualTo(ID);
            assertThat(view.getVersion()).isEqualTo(1L);
            assertThat(view.get{{Owner}}Id()).isEqualTo(OWNER_ID);
            assertThat(view.getType()).isEqualTo(TYPE);
        }

        @Test
        @DisplayName("refuses version 0")
        void refusesVersionZero() {
            refusedAsFieldInvalid(() -> {{Source}}View.create(ID, 0, OWNER_ID, TYPE));
        }

        @Test
        @DisplayName("refuses a missing id")
        void refusesMissingId() {
            refusedAsFieldInvalid(() -> {{Source}}View.create(null, 1, OWNER_ID, TYPE));
        }

        @Test
        @DisplayName("refuses a missing data field: a live copy has every one")
        void refusesMissingData() {
            refusedAsFieldInvalid(() -> {{Source}}View.create(ID, 1, null, TYPE));
            refusedAsFieldInvalid(() -> {{Source}}View.create(ID, 1, OWNER_ID, null));
        }
    }

    @Nested
    @DisplayName("requireIdentity()")
    class RequireIdentity {

        @Test
        @DisplayName("accepts an id with version 1")
        void acceptsVersionOne() {
            {{Source}}View.requireIdentity(ID, 1);
        }

        @Test
        @DisplayName("refuses version 0 and a missing id")
        void refusesVersionZeroAndMissingId() {
            refusedAsFieldInvalid(() -> {{Source}}View.requireIdentity(ID, 0));
            refusedAsFieldInvalid(() -> {{Source}}View.requireIdentity(null, 1));
        }
    }

    @Test
    @DisplayName("toString() prints the id only, never the values")
    void toStringPrintsIdOnly() {
        {{Source}}View restored = {{Source}}View.restore(ID, 3, OWNER_ID, TYPE);

        assertThat(restored.toString())
                .isEqualTo("{{Source}}View[id=" + ID + "]")
                .doesNotContain(OWNER_ID.toString())
                .doesNotContain(TYPE);
    }
}
