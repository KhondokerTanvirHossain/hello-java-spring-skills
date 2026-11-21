package {{root}}.{{feature}}.application.mapper;

import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

import {{root}}.{{feature}}.application.port.in.dto.response.{{Feature}}ResponseDto;
import {{root}}.{{feature}}.domain.{{Feature}};

/** Domain → response DTO for {{Feature}} (GUIDE §9, decided: D9). An unmapped component fails the compile. */
@Mapper
public interface {{Feature}}ResponseMapper {

    @Mapping(target = "unit", expression = "java({{featureCamel}}.getType().unit())")
    {{Feature}}ResponseDto toDto({{Feature}} {{featureCamel}});
}
