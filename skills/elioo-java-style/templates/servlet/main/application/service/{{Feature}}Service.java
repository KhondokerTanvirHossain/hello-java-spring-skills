package {{root}}.{{feature}}.application.service;

import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import {{root}}.core.security.Caller;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.util.exception.ErrorCodes;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{owner}}.application.port.in.{{Owner}}UseCase;
import {{root}}.{{owner}}.application.port.in.dto.response.{{Owner}}RefDto;
import {{root}}.{{feature}}.application.mapper.{{Feature}}ResponseMapper;
import {{root}}.{{feature}}.application.port.in.{{Feature}}UseCase;
import {{root}}.{{feature}}.application.port.in.dto.request.Create{{Feature}}RequestDto;
import {{root}}.{{feature}}.application.port.in.dto.response.{{Feature}}ResponseDto;
import {{root}}.{{feature}}.application.port.out.{{Feature}}PersistencePort;
import {{root}}.{{feature}}.domain.{{Feature}};
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Implements {@link {{Feature}}UseCase}. It orchestrates: resolve the {{owner}}, build through the
 * domain factory, save, map. The rule itself is the domain's ({{Feature}}.create; decided: D6).
 *
 * <p>The verified caller resolves to the {{owner}} through {@link {{Owner}}UseCase}, which returns a DTO
 * and refuses an unknown caller with {@code {{OWNER}}_NOT_FOUND} itself: another slice is reached
 * only through its use case, never its domain (decided: D16). Every read is scoped to the caller's
 * {{owner}}: another owner's record is "not found", never 403.
 *
 * <p>Logs follow GUIDE §7: DEBUG entry, WARN where a request is rejected, INFO outcome, DEBUG
 * pass-through with {@code ErrorCodes.of(e)}. No field of the record is logged, enums included:
 * only ids and error codes (accepted: P32).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class {{Feature}}Service implements {{Feature}}UseCase {

    private final {{Owner}}UseCase {{ownerCamel}}UseCase;
    private final {{Feature}}PersistencePort {{featureCamel}}PersistencePort;
    private final {{Feature}}ResponseMapper responseMapper;

    @Override
    @Transactional
    public {{Feature}}ResponseDto create(Caller caller, Create{{Feature}}RequestDto request) {
        log.debug("Creating {{featureCamel}}");
        try {
            {{Owner}}RefDto {{ownerCamel}} = {{ownerCamel}}UseCase.findByIdentity(caller.userId());
            {{Feature}} candidate;
            try {
                candidate = {{Feature}}.create({{ownerCamel}}.id(), request.type(), request.value());
            } catch (AppException e) {
                log.warn("{{Feature}} rejected: {{ownerCamel}}Id={}, code={}", {{ownerCamel}}.id(), e.getErrorCode());
                throw e;
            }
            {{Feature}}ResponseDto saved = responseMapper.toDto({{featureCamel}}PersistencePort.create(candidate));
            log.info("{{Feature}} created: id={}, {{ownerCamel}}Id={}", saved.id(), saved.{{ownerCamel}}Id());
            return saved;
        } catch (RuntimeException e) {
            log.debug("Creating {{featureCamel}} failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Override
    public Page<{{Feature}}ResponseDto> listOwn(Caller caller, {{Feature}}Type type, Pageable pageable) {
        log.debug("Listing {{featureCamel}}");
        try {
            {{Owner}}RefDto {{ownerCamel}} = {{ownerCamel}}UseCase.findByIdentity(caller.userId());
            Page<{{Feature}}ResponseDto> page = {{featureCamel}}PersistencePort
                    .findLiveBy{{Owner}}IdAndType({{ownerCamel}}.id(), type, pageable)
                    .map(responseMapper::toDto);
            log.debug("Listed {{featureCamel}}: count={}", page.getNumberOfElements());
            return page;
        } catch (RuntimeException e) {
            log.debug("Listing {{featureCamel}} failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Override
    public {{Feature}}ResponseDto getOwn(Caller caller, UUID id) {
        log.debug("Reading {{featureCamel}}: id={}", id);
        try {
            {{Owner}}RefDto {{ownerCamel}} = {{ownerCamel}}UseCase.findByIdentity(caller.userId());
            return {{featureCamel}}PersistencePort.findLiveByIdAnd{{Owner}}Id(id, {{ownerCamel}}.id())
                    .map(responseMapper::toDto)
                    .orElseThrow(() -> {
                        log.warn("{{Feature}} not found for the caller: id={}, {{ownerCamel}}Id={}", id, {{ownerCamel}}.id());
                        return new AppException(ErrorCode.{{FEATURE}}_NOT_FOUND);
                    });
        } catch (RuntimeException e) {
            log.debug("Reading {{featureCamel}} failed: id={}, error={}", id, ErrorCodes.of(e));
            throw e;
        }
    }
}
