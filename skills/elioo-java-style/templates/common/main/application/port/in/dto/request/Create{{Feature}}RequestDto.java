package {{root}}.{{feature}}.application.port.in.dto.request;

import java.math.BigDecimal;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;

import {{root}}.{{feature}}.domain.{{Feature}}Type;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * The request to record a {{Feature}} (GUIDE §6). A record (decided: D5). Shape only: required,
 * format, range; the business rule is the domain's ({{Feature}}.create). A decimal carries its column's
 * precision and scale ({@code @Digits}, here {@code numeric(10, 2)}): the database would round a third
 * decimal away, or refuse what rounds to zero, so the client gets 400 for it instead.
 */
public record Create{{Feature}}RequestDto(

        @Schema(description = "Kind of record.", example = "EXAMPLE")
        @NotNull(message = "Type is required")
        {{Feature}}Type type,

        @Schema(description = "FILL: what the value is.", example = "120")
        @NotNull(message = "Value is required")
        @DecimalMin(value = "0", inclusive = false, message = "Value must be positive")
        @Digits(integer = 8, fraction = 2, message = "Value has at most 8 integer digits and 2 decimals")
        BigDecimal value          // one component per field

) {
}
