package com.elioo.flags.console;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

/** {@code /flags/stale}: the flags that look forgotten (§5.5). Read-only: only GET exists. */
@Controller
public class StaleController {

    private final StaleFlags stale;

    public StaleController(StaleFlags stale) {
        this.stale = stale;
    }

    @GetMapping("/flags/stale")
    public String stale(Model model) {
        model.addAttribute("report", stale.report());
        return "stale";
    }
}
