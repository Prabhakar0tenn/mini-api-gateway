package com.prabhakar.loadtest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;

import org.junit.jupiter.api.Test;

class LoadTestConfigTest {

    @Test
    void parsesAllArguments() {
        LoadTestConfig c = LoadTestConfig.parse(new String[] {"http://localhost:8080/api/hello", "50", "30s", "my-key"});

        assertEquals("http://localhost:8080/api/hello", c.target().toString());
        assertEquals(50, c.concurrency());
        assertEquals(Duration.ofSeconds(30), c.duration());
        assertEquals("my-key", c.apiKey());
    }

    @Test
    void apiKeyIsOptional() {
        assertNull(LoadTestConfig.parse(new String[] {"http://localhost:8080/x", "1", "5"}).apiKey());
    }

    @Test
    void understandsDurationUnits() {
        assertEquals(Duration.ofSeconds(30), LoadTestConfig.parseDuration("30"));
        assertEquals(Duration.ofSeconds(30), LoadTestConfig.parseDuration("30s"));
        assertEquals(Duration.ofMinutes(2), LoadTestConfig.parseDuration("2m"));
    }

    @Test
    void rejectsBadArguments() {
        assertThrows(IllegalArgumentException.class, () -> LoadTestConfig.parse(new String[] {"http://x"}));
        assertThrows(IllegalArgumentException.class, () -> LoadTestConfig.parse(new String[] {"nonsense", "1", "5"}));
        assertThrows(IllegalArgumentException.class,
                () -> LoadTestConfig.parse(new String[] {"ftp://host/x", "1", "5"}));
        assertThrows(IllegalArgumentException.class,
                () -> LoadTestConfig.parse(new String[] {"http://localhost/x", "abc", "5"}));
        assertThrows(IllegalArgumentException.class,
                () -> LoadTestConfig.parse(new String[] {"http://localhost/x", "0", "5"}));
        assertThrows(IllegalArgumentException.class,
                () -> LoadTestConfig.parse(new String[] {"http://localhost/x", "1", "soon"}));
        assertThrows(IllegalArgumentException.class,
                () -> LoadTestConfig.parse(new String[] {"http://localhost/x", "1", "0"}));
    }
}
