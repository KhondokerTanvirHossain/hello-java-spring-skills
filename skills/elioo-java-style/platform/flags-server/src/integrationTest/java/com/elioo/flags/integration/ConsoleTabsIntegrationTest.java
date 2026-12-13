package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpResponse;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import com.elioo.flags.console.ConsoleServletConfig;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * ff4j's own console (§4, §7), mounted with ff4j's event audit off and no Jersey: every tab its
 * navigation links answers, its assets are served by this server alone, and its navigation links
 * the server's own pages. A tab that cannot work without ff4j's event repository is not linked
 * ({@code views/view-navbar.html}).
 */
@DisplayName("ff4j console")
class ConsoleTabsIntegrationTest extends AbstractFlagsServerTest {

    private static final String CONSOLE = ConsoleServletConfig.CONSOLE_PATH + "/";
    private static final Pattern HREF = Pattern.compile("href=\"([^\"]*)\"");
    private static final Pattern REFERENCE = Pattern.compile("(?:href|src|action)=\"([^\"]*)\"");
    private static final Pattern ASSET = Pattern.compile("(?:href|src)=\"(static/[^\"]+)\"");

    private ConsoleSession session;
    private final Logger rootLogger = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    @BeforeEach
    void capture() {
        session = signInAsAdmin();
        logged.start();
        rootLogger.addAppender(logged);
    }

    @AfterEach
    void release() {
        rootLogger.detachAppender(logged);
    }

    @Test
    @DisplayName("every page the sub-navigation links answers 200, with no exception shown and no ERROR logged")
    void everyLinkedConsolePageAnswers() {
        Set<String> pages = linkedPages();

        assertThat(pages).as("pages the sub-navigation links").contains(CONSOLE + "properties");
        for (String page : pages) {
            assertThat(page(page)).as(page).doesNotContain("Exception");
        }
        assertThat(logged.list).filteredOn(event -> event.getLevel().isGreaterOrEqual(Level.ERROR))
                .as("ERROR lines logged while the console answered")
                .isEmpty();
    }

    @Test
    @DisplayName("every CSS, JS and image the pages use is served by this server; no page references another site")
    void consoleAssetsAreServedLocally() {
        Set<String> assets = new LinkedHashSet<>();
        for (String page : linkedPages()) {
            String body = page(page);
            Matcher reference = REFERENCE.matcher(body);
            while (reference.find()) {
                String target = reference.group(1);
                if (target.startsWith("http://") || target.startsWith("https://")) {
                    assertThat(target).as(page + " references " + target).startsWith(baseUrl() + "/");
                }
            }
            Matcher asset = ASSET.matcher(body);
            while (asset.find()) {
                assets.add(CONSOLE + asset.group(1));
            }
        }

        assertThat(assets).as("assets the pages reference").anyMatch(path -> path.endsWith(".css"))
                .anyMatch(path -> path.endsWith(".js"))
                .anyMatch(path -> path.endsWith(".png"));
        for (String asset : assets) {
            assertThat(session.get(asset).statusCode()).as(asset).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("the navigation links the server's own pages")
    void navigationLinksOurPages() {
        String home = page(CONSOLE);
        String navigation = home.substring(home.indexOf("class=\"navbar-inner\""), home.indexOf("class=\"subnavbar-inner\""));

        assertThat(hrefs(navigation)).contains("/flags/stale", "/audit", "/admin/users", "/account/password");
    }

    @Test
    @DisplayName("the home page offers no Import (it cannot work here); its other administration shortcuts stay")
    void homeOffersNoImport() {
        String home = page(CONSOLE);

        assertThat(home).doesNotContain("modalImport", "open-ImportDialog", "name=\"flipFile\"")
                .doesNotContain("enctype=\"multipart/form-data\"")
                .contains("href=\"#modalExport\"", "href=\"#modalCreateSchema\"");
    }

    /**
     * The console's home, the features page, and every page their sub-navigation links, followed
     * page by page until no new one appears, as paths.
     */
    private Set<String> linkedPages() {
        Set<String> pages = new LinkedHashSet<>(List.of(CONSOLE, CONSOLE + "features"));
        Deque<String> toVisit = new ArrayDeque<>(pages);
        while (!toVisit.isEmpty()) {
            String current = toVisit.removeFirst();
            String body = page(current);
            int from = body.indexOf("class=\"subnavbar-inner\"");
            if (from < 0) {
                continue;
            }
            for (String href : hrefs(body.substring(from, body.indexOf("</ul>", from)))) {
                String target = href.isEmpty() || href.startsWith("#") ? null : URI.create(CONSOLE).resolve(href).toString();
                if (target != null && pages.add(target)) {
                    toVisit.addLast(target);
                }
            }
        }
        return pages;
    }

    private String page(String path) {
        HttpResponse<String> answer = session.get(path);
        assertThat(answer.statusCode()).as(path).isEqualTo(200);
        return answer.body();
    }

    private static List<String> hrefs(String html) {
        List<String> hrefs = new ArrayList<>();
        Matcher href = HREF.matcher(html);
        while (href.find()) {
            hrefs.add(href.group(1));
        }
        return hrefs;
    }
}
