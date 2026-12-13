package com.elioo.flags.console;

import org.ff4j.FF4j;
import org.ff4j.web.FF4jDispatcherServlet;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ff4j's own console ({@code ff4j-web} 3.0.0, §4), mounted as a servlet at {@value #CONSOLE_PATH}
 * on the server's {@link FF4j}. ff4j's pages are untouched except two, which this application overrides:
 * its navigation fragment, {@code views/view-navbar.html}, and its home page, {@code views/view-home.html}.
 * ff4j's template resolver reads {@code views/view-*.html} from the class path, where the application's
 * own resources come first.
 *
 * <p>The home page's override removes only the Import shortcut and its dialog. The servlet is registered
 * without a multipart config, so ff4j cannot read an uploaded file, and it stays so: an import through
 * ff4j's console writes each item in its own transaction and may switch on ff4j's autocreate and event
 * audit. Flags come from the services' registrations at deploy time (README, "The console's tabs").
 *
 * <p>The override drops the donation form, the external images and the language menu, adds links to
 * the server's own pages, and unlinks from the navigation bar the one tab that fails here
 * ({@code ConsoleTabsIntegrationTest}): <b>About</b> ({@code infos}), which links to and loads
 * images from a dozen other sites, while the console may reference only this server. Its link stays
 * only in the {@code subnavbarback} fragment, which ff4j's About page itself uses. Every other tab
 * answers. The monitoring tabs ({@code featureUsage}, {@code timeSeries}, {@code audit}) read
 * ff4j's in-memory event repository; with ff4j's event audit off it stays empty, so they show no
 * data. The server's own audit trail is {@code /audit}.
 */
@Configuration
public class ConsoleServletConfig {

    /** Where the console lives; everything under it is ff4j's servlet. */
    public static final String CONSOLE_PATH = "/ff4j-console";

    @Bean
    public ServletRegistrationBean<FF4jDispatcherServlet> ff4jConsoleServlet(FF4j ff4j) {
        FF4jDispatcherServlet servlet = new FF4jDispatcherServlet();
        // Set before init: with an FF4j already set, the servlet never looks for an FF4jProvider.
        servlet.setFf4j(ff4j);
        ServletRegistrationBean<FF4jDispatcherServlet> registration =
                new ServletRegistrationBean<>(servlet, CONSOLE_PATH + "/*");
        registration.setName("ff4jConsole");
        registration.setLoadOnStartup(1);
        return registration;
    }
}
