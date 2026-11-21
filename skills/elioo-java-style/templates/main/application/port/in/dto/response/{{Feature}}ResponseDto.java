package {{root}}.{{feature}}.application.port.in.dto.response;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import {{root}}.{{feature}}.domain.{{Feature}};
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import io.swagger.v3.oas.annotations.media.Schema;

/** A recorded {{Feature}}, as the API returns it (GUIDE §6). A record (decided: D5). */
@Schema(description = "A recorded {{Feature}}.")
public record {{Feature}}ResponseDto(
        UUID id,
        UUID {{ownerCamel}}Id,
        {{Feature}}Type type,
        BigDecimal value,          // one component per field
        String unit,
        Instant createdAt) {

    public static {{Feature}}ResponseDto from({{Feature}} {{featureCamel}}) {
        return new {{Feature}}ResponseDto(
                {{featureCamel}}.getId(),
                {{featureCamel}}.get{{Owner}}Id(),
                {{featureCamel}}.getType(),
                {{featureCamel}}.getValue(),
                {{featureCamel}}.getType().unit(),
                {{featureCamel}}.getCreatedAt());
    }
}
