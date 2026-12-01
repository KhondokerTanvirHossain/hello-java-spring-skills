package bench;

import java.time.Duration;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/** The "downstream service": answers every call after 100 ms, without blocking a thread. */
@SpringBootApplication
@RestController
public class StubApp {

    public static void main(String[] args) {
        SpringApplication.run(StubApp.class, args);
    }

    @GetMapping("/delay")
    Mono<String> delay() {
        return Mono.delay(Duration.ofMillis(100)).thenReturn("{\"status\":\"ok\"}");
    }
}
