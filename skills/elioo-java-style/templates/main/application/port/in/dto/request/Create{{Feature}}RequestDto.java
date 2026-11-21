package {{root}}.{{feature}}.application.port.in.dto.request;

import java.math.BigDecimal;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

import {{root}}.{{feature}}.domain.{{Feature}}Type;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * The request to record a {{Feature}} (GUIDE §6). A record (decided: D5). Shape only: required,
 * format, range; the business rule is the domain's ({{Feature}}.create).
 */
public record Create{{Feature}}RequestDto(

        @Schema(description = "Kind of record.", example = "EXAMPLE")
        @NotNull(message = "Type is required")
        {{Feature}}Type type,

        @Schema(description = "FILL: what the value is.", example = "120")
        @NotNull(message = "Value is required")
        @DecimalMin(value = "0", inclusive = false, message = "Value must be positive")
        BigDecimal value          // one component per field

) {
}
