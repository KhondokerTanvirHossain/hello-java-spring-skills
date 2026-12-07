package com.elioo.flags.account;

import java.time.Clock;
import java.time.Instant;

import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

/**
 * Sign-in over the local accounts. A disabled account is not enabled; an account locked until a
 * time after now is locked. One role, {@value #ROLE}, with full rights.
 */
@Service
public class ConsoleUserDetailsService implements UserDetailsService {

    static final String ROLE = "CONSOLE_USER";

    private final ConsoleUsers users;
    private final Clock clock;

    public ConsoleUserDetailsService(ConsoleUsers users, Clock clock) {
        this.users = users;
        this.clock = clock;
    }

    @Override
    public UserDetails loadUserByUsername(String username) {
        ConsoleUser user = users.findByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException("no such account"));
        boolean locked = user.lockedUntil() != null && user.lockedUntil().isAfter(Instant.now(clock));
        return User.withUsername(user.username())
                .password(user.passwordHash())
                .roles(ROLE)
                .disabled(!user.enabled())
                .accountLocked(locked)
                .build();
    }
}
