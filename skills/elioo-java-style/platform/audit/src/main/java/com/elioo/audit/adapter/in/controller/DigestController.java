package com.elioo.audit.adapter.in.controller;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import com.elioo.audit.console.ConsoleActors;
import com.elioo.audit.console.ConsoleAuditor;
import com.elioo.audit.console.ConsoleScope;
import com.elioo.audit.digest.DigestDestination;
import com.elioo.audit.digest.DigestJob;
import com.elioo.audit.digest.HeadDigest;

import lombok.extern.slf4j.Slf4j;

/**
 * The console's digests page (GUIDE §17): the latest 30 head digests, each downloadable, and a button to write
 * one now. A download and a write are each recorded as a console row before the digest is read or written. A
 * name that is not a digest's ({@code audit-heads-<yyyyMMdd'T'HHmmss'Z'>.json}) is 404 and never reaches the
 * destination, so a name cannot name another file or object.
 */
@Controller
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Slf4j
public class DigestController {

    static final int LISTED = 30;
    static final String ALREADY_WRITTEN = "A digest was already written in this second. Wait a moment, then write again.";

    private final ConsoleAuditor auditor;
    private final DigestDestination destination;
    private final DigestJob digestJob;
    private final boolean tenancy;

    public DigestController(ConsoleAuditor auditor, DigestDestination destination, DigestJob digestJob) {
        this(auditor, destination, digestJob, false);
    }

    /**
     * @param tenancy {@code elioo.audit.tenancy.enabled}: the digests hold every tenant's stream heads, so with it on only
     *                the platform-auditor reads or writes them
     */
    @Autowired
    public DigestController(ConsoleAuditor auditor, DigestDestination destination, DigestJob digestJob,
            @Value("${elioo.audit.tenancy.enabled:false}") boolean tenancy) {
        this.tenancy = tenancy;
        this.auditor = Objects.requireNonNull(auditor, "auditor");
        this.destination = Objects.requireNonNull(destination, "destination");
        this.digestJob = Objects.requireNonNull(digestJob, "digestJob");
    }

    @GetMapping("/digests")
    public ModelAndView list(Authentication authentication) {
        ConsoleScope.requirePlatform(authentication, tenancy);
        return page(HttpStatus.OK);
    }

    @GetMapping("/digests/{name}")
    public ResponseEntity<byte[]> download(@PathVariable String name, Authentication authentication) {
        ConsoleScope.requirePlatform(authentication, tenancy);
        if (!HeadDigest.isName(name)) {
            return ResponseEntity.notFound().build();
        }
        auditor.record(ConsoleAuditor.Action.DIGEST_DOWNLOAD, ConsoleActors.actor(authentication),
                ConsoleActors.roles(authentication), null, Map.of("name", name));
        Optional<byte[]> digest = destination.read(name);
        if (digest.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name).build().toString())
                .body(digest.get());
    }

    /** Writes a digest now. One already written in the same second is a 409 with a message, not an error. */
    @PostMapping("/digests")
    public Object write(Authentication authentication, RedirectAttributes redirect) {
        ConsoleScope.requirePlatform(authentication, tenancy);
        auditor.record(ConsoleAuditor.Action.DIGEST_WRITE, ConsoleActors.actor(authentication),
                ConsoleActors.roles(authentication), null, Map.of());
        HeadDigest written;
        try {
            written = digestJob.run();
        } catch (IllegalStateException e) {
            log.warn("Console digest write refused: {}", e.getClass().getSimpleName());
            return page(HttpStatus.CONFLICT).addObject("error", ALREADY_WRITTEN);
        }
        redirect.addFlashAttribute("message", "Digest " + written.name() + " written.");
        return "redirect:/digests";
    }

    private ModelAndView page(HttpStatus status) {
        List<String> names = destination.latestNames(LISTED);
        ModelAndView page = new ModelAndView("digests").addObject("names", names);
        page.setStatus(status);
        return page;
    }
}
