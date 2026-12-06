package com.elioo.flags.api;

import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

import java.util.List;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.flags.core.util.exception.AppException;
import com.elioo.flags.core.validation.ErrorCode;

/**
 * Client registration (§5.3, chain 2): a service names its route flags and switches, and the server
 * creates what is missing. A request that breaks a rule is 400 {@code FIELD_INVALID}, its detail
 * listing every broken rule by field, and nothing is written. The body was capped at 256 KB before it
 * got here ({@link BodyLimitFilter}).
 */
@RestController
public class RegistrationController {

    private final Registrar registrar;

    public RegistrationController(Registrar registrar) {
        this.registrar = registrar;
    }

    @PostMapping(path = "/flags/registrations", consumes = APPLICATION_JSON_VALUE)
    public RegistrationResult register(@RequestBody RegistrationRequest request) {
        List<String> violations = request.violations();
        if (!violations.isEmpty()) {
            throw new AppException(ErrorCode.FIELD_INVALID, String.join("; ", violations));
        }
        return registrar.register(request);
    }
}
