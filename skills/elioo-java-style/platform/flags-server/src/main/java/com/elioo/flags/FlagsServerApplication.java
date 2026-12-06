package com.elioo.flags;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

import com.elioo.flags.config.FlagsServerProperties;

/** The flags server's entry point (GUIDE §4, P47). It refuses to start with bad tokens. */
@SpringBootApplication
@EnableConfigurationProperties(FlagsServerProperties.class)
public class FlagsServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(FlagsServerApplication.class, args);
    }
}
