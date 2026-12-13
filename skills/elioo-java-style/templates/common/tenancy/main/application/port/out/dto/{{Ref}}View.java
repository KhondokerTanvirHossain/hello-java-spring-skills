package {{root}}.{{feature}}.application.port.out.dto;

import java.util.UUID;

/**
 * What the application knows of a {{Ref}} (GUIDE §18, P51): one component per field it reads. A record (decided: D5),
 * never the entity.
 */
public record {{Ref}}View(UUID id, String code, String label) {
}
