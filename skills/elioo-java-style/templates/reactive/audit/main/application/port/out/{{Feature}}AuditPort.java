package {{root}}.{{feature}}.application.port.out;

import {{root}}.core.audit.AuditAction;
import {{root}}.{{feature}}.application.port.out.dto.{{Feature}}AuditView;

import reactor.core.publisher.Mono;

/**
 * Records what is done to each {{Feature}} in the audit trail (GUIDE §17, accepted: P46). The use case
 * calls it inside its transaction, after the persistence write it describes (a change) or after the
 * record was found (a sensitive read): the trail and the change commit or roll back together.
 */
public interface {{Feature}}AuditPort {

    /** A write: {@code before} is null on create, {@code after} null on delete. */
    Mono<Void> changed({{Feature}}AuditView before, {{Feature}}AuditView after, AuditAction action);

    /** A sensitive read of one record, and why ({@code purpose}: one upper-case word, such as {@code VIEW_RECORD}). */
    Mono<Void> viewed({{Feature}}AuditView view, String purpose);
}
