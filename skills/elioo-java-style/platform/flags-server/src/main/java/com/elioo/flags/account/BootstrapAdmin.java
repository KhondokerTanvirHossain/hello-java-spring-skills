package com.elioo.flags.account;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import com.elioo.flags.config.FlagsServerProperties;

/**
 * Creates the first account on first start (§6.2). With no account and both bootstrap values set,
 * it creates that account with a temporary password; with no account and either value blank it
 * refuses startup, because nobody could sign in; with accounts present it does nothing.
 */
@Component
public class BootstrapAdmin implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(BootstrapAdmin.class);
    private static final String CREATED_BY = "system";

    private final ConsoleUsers users;
    private final PasswordEncoder passwordEncoder;
    private final FlagsServerProperties properties;

    public BootstrapAdmin(ConsoleUsers users, PasswordEncoder passwordEncoder, FlagsServerProperties properties) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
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
                    + "FLAGS_BOOTSTRAP_ADMIN_USERNAME and FLAGS_BOOTSTRAP_ADMIN_PASSWORD for the first start");
        }
        users.create(admin.username().strip(), passwordEncoder.encode(admin.password()), true, CREATED_BY);
        LOG.info("Created the bootstrap console account; its password must be changed at the first sign-in");
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
