package com.elioo.audit.adapter.in.controller;

import java.util.Objects;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.servlet.ModelAndView;

import com.elioo.audit.store.QuarantineStore;

/**
 * The console's quarantine page (GUIDE §17): how many records the service put aside, and for the newest where
 * each came from (topic, partition, offset), its failure's class and when. Never a key, value or header: they
 * hold the personal data the trail carries, and the page is how an operator learns something is wrong, not a
 * way to read it. Whoever needs the bytes reads the table as its owner.
 */
@Controller
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class QuarantineController {

    static final int LISTED = 100;

    private final QuarantineStore quarantine;

    public QuarantineController(QuarantineStore quarantine) {
        this.quarantine = Objects.requireNonNull(quarantine, "quarantine");
    }

    @GetMapping("/quarantine")
    public ModelAndView page() {
        return new ModelAndView("quarantine")
                .addObject("count", quarantine.count())
                .addObject("entries", quarantine.latest(LISTED));
    }
}
