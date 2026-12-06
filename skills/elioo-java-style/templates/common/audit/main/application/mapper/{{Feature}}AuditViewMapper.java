package {{root}}.{{feature}}.application.mapper;

import org.mapstruct.Mapper;

import {{root}}.{{feature}}.application.port.out.dto.{{Feature}}AuditView;
import {{root}}.{{feature}}.domain.{{Feature}};

/** Domain → audit view for {{Feature}} (GUIDE §17, accepted: P46). An unmapped component fails the compile. */
@Mapper
public interface {{Feature}}AuditViewMapper {

    {{Feature}}AuditView toView({{Feature}} {{featureCamel}});
}
