package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.crypto.password.PasswordEncoder;

import com.elioo.flags.account.BootstrapAdmin;
import com.elioo.flags.account.ConsoleUsers;
import com.elioo.flags.config.FlagsServerProperties;

@DisplayName("Sign-in and the bootstrap admin")
class SignInIntegrationTest extends AbstractFlagsServerTest {

    private static final String TOKEN_A = "a".repeat(40);
    private static final String TOKEN_B = "b".repeat(40);

    @Autowired
    private BootstrapAdmin bootstrapAdmin;

    @Test
    @DisplayName("an anonymous request for the console is redirected to /login")
    void anonymousConsoleRedirectsToLogin() {
        HttpResponse<String> answer = ConsoleSession.anonymous(baseUrl()).get("/ff4j-console/");

        assertThat(answer.statusCode()).isEqualTo(302);
        assertThat(answer.headers().firstValue("Location")).hasValueSatisfying(location -> assertThat(location).endsWith("/login"));
    }

    @Test
    @DisplayName("the bootstrap admin is created once, as a temporary-password account, when no account exists")
    void bootstrapAdminCreatedOnceWhenNoAccountExists() throws Exception {
        assertThat(adminRows()).isEqualTo(1);
        assertThat(appJdbc().sql("SELECT must_change_password FROM flags.console_user WHERE username = 'admin'")
                .query(Boolean.class).single()).isTrue();
        assertThat(appJdbc().sql("SELECT password_hash FROM flags.console_user WHERE username = 'admin'")
                .query(String.class).single()).startsWith("$2a$12$");

        bootstrapAdmin.run(new DefaultApplicationArguments());

        assertThat(adminRows()).isEqualTo(1);
    }

    @Test
    @DisplayName("no account and no bootstrap admin refuses to start, naming both variables")
    void noAccountAndNoBootstrapAdminRefusesStartup() {
        ConsoleUsers empty = mock(ConsoleUsers.class);
        when(empty.count()).thenReturn(0L);
        FlagsServerProperties blank = new FlagsServerProperties(List.of(TOKEN_A), List.of(TOKEN_B),
                new FlagsServerProperties.BootstrapAdmin("", ""), java.time.Duration.ofDays(30));

        new ApplicationContextRunner()
                .withBean(ConsoleUsers.class, () -> empty)
                .withBean(PasswordEncoder.class, () -> mock(PasswordEncoder.class))
                .withBean(FlagsServerProperties.class, () -> blank)
                .withBean(BootstrapAdmin.class)
                .run(context -> assertThatThrownBy(() -> context.getBean(BootstrapAdmin.class)
                        .run(new DefaultApplicationArguments()))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("FLAGS_BOOTSTRAP_ADMIN_USERNAME")
                        .hasMessageContaining("FLAGS_BOOTSTRAP_ADMIN_PASSWORD"));
    }

    @Test
    @DisplayName("a wrong password goes back to /login?error")
    void wrongPasswordStaysOnLogin() {
        ConsoleSession session = ConsoleSession.anonymous(baseUrl());
        session.get("/login");

        HttpResponse<String> answer = session.postForm("/login",
                Map.of("username", ADMIN_USERNAME, "password", "not-the-password-1"));

        assertThat(answer.statusCode()).isEqualTo(302);
        assertThat(answer.headers().firstValue("Location")).hasValueSatisfying(location -> assertThat(location).endsWith("/login?error"));
    }

    @Test
    @DisplayName("a signed-in admin reaches the console")
    void signedInAdminReachesTheConsole() {
        ConsoleSession session = ConsoleSession.signIn(baseUrl(), ADMIN_USERNAME, ADMIN_PASSWORD);

        assertThat(session.get("/ff4j-console/").statusCode()).isEqualTo(200);
    }

    private int adminRows() {
        return appJdbc().sql("SELECT count(*) FROM flags.console_user WHERE username = 'admin'")
                .query(Integer.class).single();
    }
}
