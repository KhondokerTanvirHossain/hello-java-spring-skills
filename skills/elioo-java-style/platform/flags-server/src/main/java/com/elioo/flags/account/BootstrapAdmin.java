package com.elioo.flags.account;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import com.elioo.flags.config.FlagsServerProperties;

/**
 * Creates the first account on first start (§6.2). With no account and both bootstrap values set,
 * it creates that account through {@link AccountService}, so the name and the password meet the same
 * rules as any other ({@link PasswordPolicy}) and the creation is audited; its password is temporary.
 * With no account and either value blank, or a value the rules refuse, it refuses startup, because
 * nobody could sign in; the message names the rule, never the password. With accounts present it
 * does nothing.
 */
@Component
public class BootstrapAdmin implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(BootstrapAdmin.class);
    private static final String VARIABLES = "FLAGS_BOOTSTRAP_ADMIN_USERNAME and FLAGS_BOOTSTRAP_ADMIN_PASSWORD";

    private final ConsoleUsers users;
    private final AccountService accounts;
    private final FlagsServerProperties properties;

    public BootstrapAdmin(ConsoleUsers users, AccountService accounts, FlagsServerProperties properties) {
        this.users = users;
        this.accounts = accounts;
        this.properties = properties;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (users.count() > 0) {
            return;
        }
        FlagsServerProperties.BootstrapAdmin admin = properties.bootstrapAdmin();
        if (admin == null || isBlank(admin.username()) || isBlank(admin.password())) {
            throw new IllegalStateException("no console account exists and no bootstrap admin is set: set "
                    + VARIABLES + " for the first start");
        }
        try {
            accounts.create(admin.username(), admin.password());
        } catch (AccountService.Refused refused) {
            throw new IllegalStateException("the bootstrap admin is refused: " + String.join(" ", refused.reasons()) + " Set "
                    + VARIABLES + " to values the rules accept");
        }
        LOG.info("Created the bootstrap console account; its password must be changed at the first sign-in");
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
