package {{root}}.{{feature}}.application.port.in.dto.response;

import java.math.BigDecimal;
import java.time.Instant;

import {{root}}.{{feature}}.domain.{{Feature}};
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * What the API returns for one {{Feature}}. Leaves out audit actors and deleted_at.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "A recorded {{Feature}}.")
public class {{Feature}}ResponseDto {

    private String id;
    private String {{ownerCamel}}Id;
    private {{Feature}}Type type;
    private BigDecimal value;          // one field per column
    private String unit;
    private Instant createdAt;

    public static {{Feature}}ResponseDto from({{Feature}} {{featureCamel}}) {
        return {{Feature}}ResponseDto.builder()
                .id({{featureCamel}}.getId())
                .{{ownerCamel}}Id({{featureCamel}}.get{{Owner}}Id())
                .type({{featureCamel}}.getType())
                .value({{featureCamel}}.getValue())
                .unit({{featureCamel}}.getType().unit())
                .createdAt({{featureCamel}}.getCreatedAt())
                .build();
    }
}
