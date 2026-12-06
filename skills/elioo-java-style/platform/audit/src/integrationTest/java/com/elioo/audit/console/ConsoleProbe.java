package com.elioo.audit.console;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** A page for the security tests to reach; on only when a test asks ({@code elioo.test.console-probe}). */
@RestController
@ConditionalOnProperty(name = "elioo.test.console-probe", havingValue = "true")
class ConsoleProbe {

    @GetMapping("/console-probe")
    String read() {
        return "probe";
    }

    @PostMapping("/console-probe")
    String write() {
        return "probe";
    }
}
