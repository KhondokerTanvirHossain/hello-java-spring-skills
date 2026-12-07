package {{root}}.{{feature}}.application.port.out.dto;

import java.math.BigDecimal;
import java.util.UUID;

import {{root}}.core.audit.AuditSubject;
import {{root}}.{{feature}}.domain.{{Feature}}Type;

/**
 * What the audit trail knows of each {{Feature}} (GUIDE §17, accepted: P46): one component per field the
 * trail may show, in the order the event lists them. A record (decided: D5), never the domain: the
 * trail's shape changes on its own and the audit service reads it long after the domain moved on.
 *
 * <p>{@code {{ownerCamel}}Id} is the data subject: every event about this {{owner}} is one search across
 * services. The entity's own id is {@code id}.
 *
 * <p>FILL: annotate every password, token or key component {@code @AuditSecret}: the kit drops it from
 * every event, changed or not. Add every other field the trail should show; leave out what it should not.
 */
public record {{Feature}}AuditView(
        UUID id,
        @AuditSubject UUID {{ownerCamel}}Id,
        {{Feature}}Type type,
        BigDecimal value) {            // one component per field, as the domain has it
}
