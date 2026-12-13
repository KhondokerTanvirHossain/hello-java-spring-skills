package com.elioo.flags.integration;

import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * A browser for the tests: the JDK {@link HttpClient} with a cookie manager, so the session cookie
 * travels, and with redirects left alone, so a test sees the 302 itself. A form post carries the
 * {@code _csrf} token of the last page this session fetched that had one.
 */
final class ConsoleSession {

    private static final Pattern CSRF = Pattern.compile("name=\"_csrf\"\\s+value=\"([^\"]+)\"");
    private static final String PASSWORD_PAGE = "/account/password";

    private final String baseUrl;
    private final HttpClient client = HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private String csrf;

    private ConsoleSession(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    /** A session that has not signed in. */
    static ConsoleSession anonymous(String baseUrl) {
        return new ConsoleSession(baseUrl);
    }

    /** Signs in through the login form; fails the test when the server does not accept the account or asks for a new password. */
    static ConsoleSession signIn(String baseUrl, String user, String password) {
        return signIn(baseUrl, user, password, null);
    }

    /**
     * Signs in through the login form and, when the server sends the account to {@value #PASSWORD_PAGE}
     * (a temporary password), changes it to {@code newPassword}. Fails the test when the server does not
     * accept the account, or asks for a change and {@code newPassword} is null. Ends on a page that
     * carries a {@code _csrf} token: sign-in rotates the token, so the sign-in page's is stale.
     */
    static ConsoleSession signIn(String baseUrl, String user, String password, String newPassword) {
        ConsoleSession session = anonymous(baseUrl);
        HttpResponse<String> answer = session.submitSignIn(user, password);
        String location = session.location(answer);
        if (answer.statusCode() != 302 || location.startsWith("/login")) {
            throw new IllegalStateException("sign-in as " + user + " answered " + answer.statusCode() + " " + location);
        }
        HttpResponse<String> landing = session.get(location);
        if (landing.statusCode() == 302 && session.location(landing).equals(PASSWORD_PAGE)) {
            if (newPassword == null) {
                throw new IllegalStateException("sign-in as " + user + " must change its temporary password");
            }
            session.get(PASSWORD_PAGE);
            HttpResponse<String> changed = session.postForm(PASSWORD_PAGE,
                    Map.of("current", password, "password", newPassword, "confirm", newPassword));
            if (changed.statusCode() != 302) {
                throw new IllegalStateException("the password change of " + user + " answered " + changed.statusCode());
            }
        }
        session.get(PASSWORD_PAGE);
        return session;
    }

    /** Opens the sign-in page and posts the form; the answer is the server's, whatever it is. */
    HttpResponse<String> submitSignIn(String user, String password) {
        get("/login");
        return postForm("/login", Map.of("username", user, "password", password));
    }

    /** Signs out through the form every page carries. */
    HttpResponse<String> signOut() {
        return postForm("/logout", Map.of());
    }

    /** A redirect's target as a path on this server (the server may name it in full). */
    String location(HttpResponse<String> answer) {
        String location = answer.headers().firstValue("Location").orElse("");
        return location.startsWith(baseUrl) ? location.substring(baseUrl.length()) : location;
    }

    HttpResponse<String> get(String path) {
        return get(path, Map.of());
    }

    HttpResponse<String> get(String path, Map<String, String> headers) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path)).GET();
        headers.forEach(request::header);
        return send(request.build());
    }

    /** A GET whose body is kept as bytes, for pictures. */
    HttpResponse<byte[]> getBytes(String path) {
        try {
            return client.send(HttpRequest.newBuilder(URI.create(baseUrl + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException failure) {
            throw new IllegalStateException("GET " + path + " failed", failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("GET " + path + " interrupted", interrupted);
        }
    }

    HttpResponse<String> postForm(String path, Map<String, String> fields) {
        Map<String, String> all = new java.util.LinkedHashMap<>(fields);
        if (csrf != null) {
            all.putIfAbsent("_csrf", csrf);
        }
        String body = all.entrySet().stream()
                .map(field -> encode(field.getKey()) + "=" + encode(field.getValue()))
                .collect(Collectors.joining("&"));
        return send(HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build());
    }

    /** A request with any method and no body, carrying the session's CSRF token as a header. */
    HttpResponse<String> request(String method, String path) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (csrf != null) {
            request.header("X-CSRF-TOKEN", csrf);
        }
        return send(request.build());
    }

    /** A form post that carries no {@code _csrf}, as ff4j's console pages and a cross-site page send it. */
    HttpResponse<String> postFormWithoutCsrf(String path, Map<String, String> fields, Map<String, String> headers) {
        String body = fields.entrySet().stream()
                .map(field -> encode(field.getKey()) + "=" + encode(field.getValue()))
                .collect(Collectors.joining("&"));
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        headers.forEach(request::header);
        return send(request.build());
    }

    /**
     * A multipart form post with one file, carrying no {@code _csrf}, as ff4j's Import dialog sends it: the fields,
     * then the file under {@code fileField}.
     */
    HttpResponse<String> postFileWithoutCsrf(String path, Map<String, String> fields, String fileField, String fileName,
            String content, Map<String, String> headers) {
        String boundary = "----flags-test-" + UUID.randomUUID();
        StringBuilder body = new StringBuilder();
        fields.forEach((name, value) -> body.append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"").append(name).append("\"\r\n\r\n")
                .append(value).append("\r\n"));
        body.append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"").append(fileField).append("\"; filename=\"")
                .append(fileName).append("\"\r\n")
                .append("Content-Type: application/octet-stream\r\n\r\n")
                .append(content).append("\r\n")
                .append("--").append(boundary).append("--\r\n");
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        headers.forEach(request::header);
        return send(request.build());
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            Matcher token = CSRF.matcher(response.body());
            if (token.find()) {
                csrf = token.group(1);
            }
            return response;
        } catch (IOException failure) {
            throw new IllegalStateException(request.method() + " " + request.uri() + " failed", failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(request.method() + " " + request.uri() + " interrupted", interrupted);
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
