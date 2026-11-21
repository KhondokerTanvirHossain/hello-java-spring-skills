package {{root}};

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** The service's entry point (GUIDE §4). */
@SpringBootApplication
public class {{Application}} {

    public static void main(String[] args) {
        SpringApplication.run({{Application}}.class, args);
    }
}
