package com.elioo.flags.account;

import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * {@code /admin/users}: every console user manages the accounts (§6.2, one role). It lists them and
 * creates, disables, enables and resets the password of one. There is no delete: an account is
 * disabled, never deleted, so its audit history keeps a name that exists. A change the rules refuse
 * shows the page again, with what is wrong, as 400; a change made goes back to the list.
 */
@Controller
@RequestMapping(AdminUsersController.PAGE)
public class AdminUsersController {

    static final String PAGE = "/admin/users";
    private static final String VIEW = "users";
    private static final String BACK = "redirect:" + PAGE;
    private static final String NOTICE = "notice";

    private final AccountService accounts;
    private final ConsoleUsers users;
    private final Clock clock;

    public AdminUsersController(AccountService accounts, ConsoleUsers users, Clock clock) {
        this.accounts = accounts;
        this.users = users;
        this.clock = clock;
    }

    @GetMapping
    public String list(Principal principal, Model model) {
        return page(principal, model, List.of(), "");
    }

    @PostMapping
    public String create(Principal principal, @RequestParam(defaultValue = "") String username,
            @RequestParam(defaultValue = "") String password, Model model, HttpServletResponse response,
            RedirectAttributes redirect) {
        try {
            ConsoleUser created = accounts.create(username, password);
            redirect.addFlashAttribute(NOTICE, "Account " + created.username()
                    + " created. Its password is temporary: it must be changed at the first sign-in.");
            return BACK;
        } catch (AccountService.Refused refused) {
            return refused(principal, model, response, refused, username);
        }
    }

    @PostMapping("/{id}/disable")
    public String disable(Principal principal, @PathVariable UUID id, Model model, HttpServletResponse response,
            RedirectAttributes redirect) {
        try {
            accounts.disable(id, principal.getName());
            redirect.addFlashAttribute(NOTICE, "Account disabled. Its open sessions end at their next request.");
            return BACK;
        } catch (AccountService.Refused refused) {
            return refused(principal, model, response, refused, "");
        }
    }

    @PostMapping("/{id}/enable")
    public String enable(Principal principal, @PathVariable UUID id, Model model, HttpServletResponse response,
            RedirectAttributes redirect) {
        try {
            accounts.enable(id);
            redirect.addFlashAttribute(NOTICE, "Account enabled.");
            return BACK;
        } catch (AccountService.Refused refused) {
            return refused(principal, model, response, refused, "");
        }
    }

    @PostMapping("/{id}/reset-password")
    public String resetPassword(Principal principal, @PathVariable UUID id,
            @RequestParam(defaultValue = "") String password, Model model, HttpServletResponse response,
            RedirectAttributes redirect) {
        try {
            accounts.resetPassword(id, password);
            redirect.addFlashAttribute(NOTICE, "Password reset. It is temporary: it must be changed at the next "
                    + "sign-in, and the account is unlocked.");
            return BACK;
        } catch (AccountService.Refused refused) {
            return refused(principal, model, response, refused, "");
        }
    }

    private String refused(Principal principal, Model model, HttpServletResponse response,
            AccountService.Refused refused, String username) {
        response.setStatus(HttpStatus.BAD_REQUEST.value());
        return page(principal, model, refused.reasons(), username);
    }

    private String page(Principal principal, Model model, List<String> errors, String username) {
        Instant now = Instant.now(clock);
        List<AccountRow> rows = users.listAll().stream()
                .map(user -> new AccountRow(user.id(), user.username(), user.enabled(), user.mustChangePassword(),
                        user.lockedUntil() != null && user.lockedUntil().isAfter(now),
                        user.username().equals(principal.getName())))
                .toList();
        model.addAttribute("accounts", rows);
        model.addAttribute("errors", errors);
        model.addAttribute("username", username);
        model.addAttribute("minLength", PasswordPolicy.MIN_LENGTH);
        return VIEW;
    }

    /** One line of the list; {@code self} is the person looking at it. */
    public record AccountRow(UUID id, String username, boolean enabled, boolean mustChangePassword, boolean locked,
            boolean self) {
    }
}
