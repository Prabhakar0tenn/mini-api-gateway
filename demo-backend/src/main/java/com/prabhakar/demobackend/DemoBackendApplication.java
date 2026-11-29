package com.prabhakar.demobackend;

import java.util.Map;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class DemoBackendApplication {

    private static final int DEFAULT_PORT = 8081;

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(DemoBackendApplication.class);
        // "java -jar demo-backend.jar 8082" -> first CLI argument is the port.
        // Default properties have the lowest priority, so --server.port=... still wins if someone passes it.
        app.setDefaultProperties(Map.of("server.port", parsePort(args)));
        app.run(args);
    }

    private static int parsePort(String[] args) {
        if (args.length > 0 && args[0].matches("\\d{2,5}")) {
            return Integer.parseInt(args[0]);
        }
        return DEFAULT_PORT;
    }
}
