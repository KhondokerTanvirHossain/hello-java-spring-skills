package bench;

import java.time.LocalDate;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

/** WebFlux + R2DBC: the elioo kit's stack. */
@SpringBootApplication
@RestController
public class ReactiveApp {

    record Patient(int id, String fullName, LocalDate dateOfBirth) { }

    private final DatabaseClient db;
    private final WebClient client;

    ReactiveApp(DatabaseClient db, @Value("${stub.url}") String stubUrl,
                @Value("${bench.default-pool:false}") boolean defaultPool) {
        this.db = db;
        // Reactor Netty's default pool caps connections at 2 x cores; lift it so the client is not the bottleneck.
        // bench.default-pool=true keeps the library default, to show what that default does.
        this.client = defaultPool
                ? WebClient.builder().baseUrl(stubUrl).build()
                : WebClient.builder().baseUrl(stubUrl).clientConnector(new ReactorClientHttpConnector(HttpClient.create(
                        ConnectionProvider.builder("bench").maxConnections(20_000).pendingAcquireMaxCount(-1).build()))).build();
    }

    public static void main(String[] args) {
        SpringApplication.run(ReactiveApp.class, args);
    }

    @GetMapping("/db/{id}")
    Mono<Patient> db(@PathVariable int id) {
        return db.sql("SELECT id, full_name, date_of_birth FROM patient WHERE id = :id")
                .bind("id", id)
                .map(row -> new Patient(row.get("id", Integer.class), row.get("full_name", String.class),
                        row.get("date_of_birth", LocalDate.class)))
                .one();
    }

    @GetMapping("/remote")
    Mono<String> remote() {
        return client.get().uri("/delay").retrieve().bodyToMono(String.class);
    }
}
