package {{root}}.{{feature}}.adapter.in.controller;

import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import {{root}}.core.idempotency.IdempotencyKey;
import {{root}}.core.response.ApiResponse;
import {{root}}.core.response.PaginationMeta;
import {{root}}.core.security.Caller;
import {{root}}.core.util.exception.ErrorCodes;
import {{root}}.{{feature}}.application.port.in.{{Feature}}UseCase;
import {{root}}.{{feature}}.application.port.in.dto.request.Create{{Feature}}RequestDto;
import {{root}}.{{feature}}.application.port.in.dto.response.{{Feature}}ResponseDto;
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * A {{owner}}'s own {{Feature}} records.
 *
 * <ul>
 *   <li>POST /api/v1/{{service}}/{{role}}/{{resource}} - create one</li>
 *   <li>GET  /api/v1/{{service}}/{{role}}/{{resource}}?type=&amp;page=&amp;size=&amp;sort= - one page of the caller's records of one type</li>
 *   <li>GET  /api/v1/{{service}}/{{role}}/{{resource}}/{id} - one of the caller's records</li>
 * </ul>
 *
 * <p>The {@link Caller} is the verified token's subject and roles (GUIDE §6, decided: D4), never
 * an id from the path or body. The create is idempotent (GUIDE §6, accepted: P44): it needs an
 * {@code Idempotency-Key} header, a UUID per user action that the client resends unchanged on a
 * retry, and the retry answers the first record instead of a second one; without the header it is
 * 400 {@code FIELD_REQUIRED}. HTTP binding only: no business rule lives in this class. Plain
 * return types: the request runs on its own virtual thread.
 */
@RestController
@RequestMapping("/api/v1/{{service}}/{{role}}/{{resource}}")
@Tag(name = "{{Feature}}", description = "FILL: one line on what the endpoints do")
@RequiredArgsConstructor
@Slf4j
public class {{Feature}}Controller {

    private final {{Feature}}UseCase useCase;

    @Operation(
        summary = "Create a {{Feature}}",
        description = "FILL: what it does and which ErrorCodes it can answer with.",
        parameters = @Parameter(in = ParameterIn.HEADER, name = "Idempotency-Key", required = true,
            description = "A UUID per user action; resend the same one on a retry")
    )
    @PostMapping
    public ResponseEntity<ApiResponse<{{Feature}}ResponseDto>> create(
            @Parameter(hidden = true) Caller caller,
            @Parameter(hidden = true) IdempotencyKey key,
            @Valid @RequestBody Create{{Feature}}RequestDto request) {

        log.debug("POST /{{role}}/{{resource}}");

        try {
            ResponseEntity<ApiResponse<{{Feature}}ResponseDto>> response = ResponseEntity
                .status(HttpStatus.CREATED)
                .body(ApiResponse.created(useCase.create(caller, request, key.withCommand(request)), "{{Feature}} created successfully"));
            log.debug("POST /{{role}}/{{resource}} done: status={}", response.getStatusCode());
            return response;
        } catch (RuntimeException e) {
            log.debug("POST /{{role}}/{{resource}} failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Operation(
        summary = "List the caller's {{Feature}} records",
        description = "Live records of one type, one page, newest first unless sort= says otherwise "
            + "(a property of the record; any other name is 400 FIELD_INVALID). Always enveloped with meta.pagination."
    )
    @GetMapping
    public ResponseEntity<ApiResponse<List<{{Feature}}ResponseDto>>> listOwn(
            @Parameter(hidden = true) Caller caller,
            @RequestParam("type") {{Feature}}Type type,
            @PageableDefault(size = 20, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {

        log.debug("GET /{{role}}/{{resource}}");

        try {
            Page<{{Feature}}ResponseDto> page = useCase.listOwn(caller, type, pageable);
            ResponseEntity<ApiResponse<List<{{Feature}}ResponseDto>>> response = ResponseEntity.ok(
                ApiResponse.ok(page.getContent(), "{{Feature}} records retrieved successfully",
                    PaginationMeta.of(page.getNumber(), page.getSize(), page.getTotalElements())));
            log.debug("GET /{{role}}/{{resource}} done: status={}", response.getStatusCode());
            return response;
        } catch (RuntimeException e) {
            log.debug("GET /{{role}}/{{resource}} failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Operation(
        summary = "Read one of the caller's {{Feature}} records",
        description = "404 {{FEATURE}}_NOT_FOUND for an id that is not the caller's, never 403."
    )
    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<{{Feature}}ResponseDto>> getOwn(
            @Parameter(hidden = true) Caller caller,
            @PathVariable("id") UUID id) {
        log.debug("GET /{{role}}/{{resource}}/{id} id={}", id);
        try {
            ResponseEntity<ApiResponse<{{Feature}}ResponseDto>> response =
                ResponseEntity.ok(ApiResponse.ok(useCase.getOwn(caller, id), "{{Feature}} retrieved successfully"));
            log.debug("GET /{{role}}/{{resource}}/{id} done: status={}", response.getStatusCode());
            return response;
        } catch (RuntimeException e) {
            log.debug("GET /{{role}}/{{resource}}/{id} failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }
}
