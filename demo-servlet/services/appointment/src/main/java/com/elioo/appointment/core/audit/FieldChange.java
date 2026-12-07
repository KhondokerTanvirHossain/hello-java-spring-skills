package com.elioo.appointment.core.audit;

import tools.jackson.databind.JsonNode;

/**
 * One field's value before and after, as JSON; a JSON null where the entity did not exist.
 *
 * @param before the old value
 * @param after  the new value
 */
public record FieldChange(JsonNode before, JsonNode after) {
}
