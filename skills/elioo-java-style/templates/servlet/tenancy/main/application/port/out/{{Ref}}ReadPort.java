package {{root}}.{{feature}}.application.port.out;

import java.util.Optional;

import {{root}}.{{feature}}.application.port.out.dto.{{Ref}}View;

/**
 * Reads the {{Ref}} reference data (GUIDE §10, P51): shared by every tenant, read in the caller's tenant transaction
 * and never written by the service.
 */
public interface {{Ref}}ReadPort {

    Optional<{{Ref}}View> findByCode(String code);
}
