package {{root}}.{{feature}}.application.port.in.dto.request;

import java.math.BigDecimal;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

import {{root}}.{{feature}}.domain.{{Feature}}Type;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request body for {@code POST /api/v1/{{service}}/{{role}}/{{resource}}}.
 *
 * <p>Bean Validation only. Rules that need two fields together live in the domain.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Create{{Feature}}RequestDto {

    @Schema(description = "Kind of record.", example = "EXAMPLE")
    @NotNull(message = "Type is required")
    private {{Feature}}Type type;

    @Schema(description = "FILL: what the value is.", example = "120")
    @NotNull(message = "Value is required")
    @DecimalMin(value = "0", inclusive = false, message = "Value must be positive")
    private BigDecimal value;          // one field per column
}
