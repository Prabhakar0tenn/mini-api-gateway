package com.prabhakar.gateway.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;

import com.prabhakar.gateway.lb.RequestContext;

class BackendRegistryTest {

    private final BackendRegistry registry = new BackendRegistry();

    @Test
    void addAssignsUniqueIdsAndKeepsOrder() {
        Backend a = registry.add("http://localhost:1", 1);
        Backend b = registry.add("http://localhost:2", 3);

        assertThat(registry.all()).containsExactly(a, b);
        assertThat(a.id()).isNotEqualTo(b.id());
        assertThat(b.weight()).isEqualTo(3);
    }

    @Test
    void trailingSlashIsRemoved() {
        assertThat(registry.add("http://localhost:1/", 1).url().toString()).isEqualTo("http://localhost:1");
    }

    @Test
    void removeDeletesOnlyThatBackendAndIdsAreNotReused() {
        Backend a = registry.add("http://localhost:1", 1);
        Backend b = registry.add("http://localhost:2", 1);

        assertThat(registry.remove(a.id())).isTrue();
        assertThat(registry.remove(a.id())).isFalse();
        Backend c = registry.add("http://localhost:3", 1);

        assertThat(registry.all()).containsExactly(b, c);
        assertThat(c.id()).isNotEqualTo(a.id());
        assertThat(registry.findById(b.id())).contains(b);
        assertThat(registry.findById(a.id())).isEmpty();
    }

    @Test
    void rejectsInvalidInput() {
        assertThatThrownBy(() -> registry.add(null, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> registry.add("not a url", 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> registry.add("ftp://host:21", 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> registry.add("http://localhost:1", 0)).isInstanceOf(IllegalArgumentException.class);
        assertThat(registry.all()).isEmpty();
    }

    @Test
    void allReturnsAnImmutableSnapshot() {
        Backend a = registry.add("http://localhost:1", 1);
        List<Backend> snapshot = registry.all();

        registry.add("http://localhost:2", 1);

        assertThat(snapshot).containsExactly(a);
        assertThatThrownBy(() -> snapshot.add(a)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void eligibleSkipsUnhealthyAndExcludedBackends() {
        Backend a = registry.add("http://localhost:1", 1);
        Backend b = registry.add("http://localhost:2", 1);
        Backend c = registry.add("http://localhost:3", 1);
        b.setState(HealthState.UNHEALTHY);

        RequestContext ctx = new RequestContext("1.1.1.1", null, "GET", "/", Set.of(c.id()));

        assertThat(registry.eligible(ctx)).containsExactly(a);
    }

    @Test
    void concurrentAddsDoNotLoseBackends() throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(50)) {
            List<Future<Backend>> futures = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                int port = 1000 + i;
                futures.add(pool.submit(() -> registry.add("http://localhost:" + port, 1)));
            }
            Set<String> ids = new HashSet<>();
            for (Future<Backend> f : futures) {
                ids.add(f.get().id());
            }
            assertThat(ids).hasSize(200);
        }

        assertThat(registry.all()).hasSize(200);
    }
}
