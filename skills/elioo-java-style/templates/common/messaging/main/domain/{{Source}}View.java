package {{root}}.{{feature}}.domain;

import java.util.UUID;

import {{root}}.core.base.BaseDomain;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;

import lombok.Getter;

/**
 * This service's copy of a {{Source}} (GUIDE §5, §16, accepted: P50): only the fields it reads, at
 * the version of the last event applied. The owner's id is its id. Always valid (decided: D5, D6):
 * {@link #create} applies the rule, {@link #restore} rebuilds a stored row; no setters.
 * {@code toString()} prints the id only.
 */
@Getter
public final class {{Source}}View implements BaseDomain {

    private final UUID id;
    private final long version;
    private final UUID {{ownerCamel}}Id;
    private final String type;          // FILL: one field per column the copy keeps

    private {{Source}}View(UUID id, long version, UUID {{ownerCamel}}Id, String type) {
        this.id = id;
        this.version = version;
        this.{{ownerCamel}}Id = {{ownerCamel}}Id;
        this.type = type;
    }

    /**
     * The copy an event describes; refuses a missing id, a version below 1 or a missing data field
     * with {@code FIELD_INVALID}. The view table's CHECK mirrors the data rule.
     */
    public static {{Source}}View create(UUID id, long version, UUID {{ownerCamel}}Id, String type) {
        requireIdentity(id, version);
        if ({{ownerCamel}}Id == null || type == null) {
            throw new AppException(ErrorCode.FIELD_INVALID, "A live {{Source}} copy has every data field");
        }
        return new {{Source}}View(id, version, {{ownerCamel}}Id, type);
    }

    /** A stored row, rebuilt by the persistence adapter. */
    public static {{Source}}View restore(UUID id, long version, UUID {{ownerCamel}}Id, String type) {
        return new {{Source}}View(id, version, {{ownerCamel}}Id, type);
    }

    /** What every event of a {{Source}} has, a {@code DELETED} one included: its id and a version from 1. */
    public static void requireIdentity(UUID id, long version) {
        if (id == null || version < 1) {
            throw new AppException(ErrorCode.FIELD_INVALID, "A {{Source}} change has an id and a version from 1");
        }
    }

    @Override
    public String toString() {
        return "{{Source}}View[id=" + id + "]";
    }
}
