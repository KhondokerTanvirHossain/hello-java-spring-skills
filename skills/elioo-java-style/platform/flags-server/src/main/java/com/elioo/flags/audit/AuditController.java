package com.elioo.flags.audit;

import java.time.LocalDate;
import java.util.List;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

/** {@code /audit}: the audit trail, newest first (§5.7). Read-only: only GET exists, and nothing here edits a row. */
@Controller
public class AuditController {

    private final AuditTrail trail;

    public AuditController(AuditTrail trail) {
        this.trail = trail;
    }

    @GetMapping("/audit")
    public String audit(@RequestParam(required = false) String target, @RequestParam(required = false) String actor,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "0") int page, Model model) {
        int current = Math.max(page, 0);
        List<AuditEvent> events = trail.find(new AuditQuery(target, actor, from, to, current));
        model.addAttribute("events", events);
        model.addAttribute("target", target == null ? "" : target);
        model.addAttribute("actor", actor == null ? "" : actor);
        model.addAttribute("from", from);
        model.addAttribute("to", to);
        model.addAttribute("page", current);
        model.addAttribute("hasNext", events.size() == AuditQuery.PAGE_SIZE);
        return "audit";
    }
}
