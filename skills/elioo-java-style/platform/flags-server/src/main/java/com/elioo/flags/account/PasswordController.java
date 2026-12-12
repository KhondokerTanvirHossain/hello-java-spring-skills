package com.elioo.flags.account;

import java.security.Principal;
import java.util.List;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

import com.elioo.flags.console.ConsoleServletConfig;

/**
 * {@code /account/password}: the signed-in person changes their own password (§6.2). A temporary
 * password sends every other page here ({@link AccountStateFilter}) until it is changed. A refused
 * change shows the page again, with what is wrong, as 400. A change signs out the account's other
 * sessions; this one takes the new credentials version and stays signed in.
 */
@Controller
@RequestMapping(AccountStateFilter.PASSWORD_PAGE)
public class PasswordController {

    static final String DIFFERENT_CONFIRMATION = "The two new passwords differ.";
    private static final String VIEW = "password";

    private final AccountService accounts;
    private final ConsoleUsers users;

    public PasswordController(AccountService accounts, ConsoleUsers users) {
        this.accounts = accounts;
        this.users = users;
    }

    @GetMapping
    public String form(Principal principal, Model model) {
        return page(principal, model, List.of());
    }

    @PostMapping
    public String change(Principal principal, @RequestParam(defaultValue = "") String current,
            @RequestParam(defaultValue = "") String password, @RequestParam(defaultValue = "") String confirm,
            Model model, HttpSession session, HttpServletResponse response) {
        List<String> errors;
        if (!password.equals(confirm)) {
            errors = List.of(DIFFERENT_CONFIRMATION);
        } else {
            try {
                ConsolePrincipal.stamp(session, accounts.changeOwnPassword(principal.getName(), current, password));
                return "redirect:" + ConsoleServletConfig.CONSOLE_PATH + "/";
            } catch (AccountService.Refused refused) {
                errors = refused.reasons();
            }
        }
        response.setStatus(HttpStatus.BAD_REQUEST.value());
        return page(principal, model, errors);
    }

    private String page(Principal principal, Model model, List<String> errors) {
        boolean temporary = users.findByUsername(principal.getName()).map(ConsoleUser::mustChangePassword).orElse(false);
        model.addAttribute("temporary", temporary);
        model.addAttribute("errors", errors);
        model.addAttribute("minLength", PasswordPolicy.MIN_LENGTH);
        model.addAttribute("maxBytes", PasswordPolicy.MAX_BYTES);
        return VIEW;
    }
}
