package bench;

import java.net.http.HttpClient;
import java.time.LocalDate;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.ReactorClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

import reactor.netty.resources.ConnectionProvider;

/** Spring MVC + JDBC: platform threads, or virtual threads with spring.threads.virtual.enabled=true. */
@SpringBootApplication
@RestController
public class MvcApp {

    record Patient(int id, String fullName, LocalDate dateOfBirth) { }

    private final JdbcClient jdbc;
    private final RestClient client;

    MvcApp(JdbcClient jdbc, @Value("${stub.url}") String stubUrl, @Value("${bench.client:jdk}") String clientKind) {
        this.jdbc = jdbc;
        // jdk: the JDK HttpClient. netty: Reactor Netty, the same client and pool limit WebFlux uses.
        ClientHttpRequestFactory factory = "netty".equals(clientKind)
                ? new ReactorClientHttpRequestFactory(reactor.netty.http.client.HttpClient.create(
                        ConnectionProvider.builder("bench").maxConnections(20_000).pendingAcquireMaxCount(-1).build()))
                : new JdkClientHttpRequestFactory(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build());
        this.client = RestClient.builder().baseUrl(stubUrl).requestFactory(factory).build();
    }

    public static void main(String[] args) {
        SpringApplication.run(MvcApp.class, args);
    }

    @GetMapping("/db/{id}")
    Patient db(@PathVariable int id) {
        return jdbc.sql("SELECT id, full_name, date_of_birth FROM patient WHERE id = :id")
                .param("id", id)
                .query((rs, n) -> new Patient(rs.getInt("id"), rs.getString("full_name"), rs.getObject("date_of_birth", LocalDate.class)))
                .single();
    }

    @GetMapping("/remote")
    String remote() {
        return client.get().uri("/delay").retrieve().body(String.class);
    }
}
