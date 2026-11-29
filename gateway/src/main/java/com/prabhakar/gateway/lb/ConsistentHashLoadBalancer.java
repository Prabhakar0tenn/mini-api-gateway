package com.prabhakar.gateway.lb;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;

import com.prabhakar.gateway.health.Backend;
import com.prabhakar.gateway.health.BackendRegistry;

/**
 * Consistent hashing: the same client key (API key or IP) always goes to the same backend,
 * and adding or removing a backend moves only a small share of the keys.
 *
 * How it works:
 *  - Imagine a circle of numbers 0..2^64. Every backend is placed on the circle at many points
 *    ("virtual nodes"), at hash("url#0"), hash("url#1"), ... A TreeMap keeps the points sorted.
 *  - To route a request, hash its key to a point on the circle and walk clockwise to the first
 *    backend point. TreeMap.ceilingEntry does that lookup in O(log n).
 *  - Virtual nodes matter: with one point per backend the circle is split very unevenly.
 *    With ~100 points each, every backend owns close to an equal share.
 *  - If the chosen backend is unhealthy, keep walking clockwise to the next healthy one. Only the keys
 *    of the unhealthy backend move, and they return when it recovers.
 */
public class ConsistentHashLoadBalancer implements LoadBalancer {

    /** The ring plus the exact backend list it was built from. Immutable once built. */
    private record Ring(List<Backend> source, NavigableMap<Long, Backend> points) {
    }

    private final BackendRegistry registry;
    private final int virtualNodes;

    // volatile + immutable Ring: readers never see a half-built ring. Rebuilt only when the backend list
    // changes (admin add/remove). If two threads rebuild at the same moment they produce identical rings,
    // so whichever write wins is fine and no lock is needed.
    private volatile Ring ring;

    public ConsistentHashLoadBalancer(BackendRegistry registry, int virtualNodes) {
        if (virtualNodes < 1) {
            throw new IllegalArgumentException("virtualNodes must be >= 1");
        }
        this.registry = registry;
        this.virtualNodes = virtualNodes;
    }

    @Override
    public Optional<Backend> choose(RequestContext ctx) {
        Ring current = currentRing();
        if (current.points().isEmpty()) {
            return Optional.empty();
        }

        long position = hash(ctx.clientKey());

        // Walk clockwise starting at the key's position, then wrap around to the start of the circle.
        Optional<Backend> found = firstEligible(current.points().tailMap(position, true), ctx);
        if (found.isPresent()) {
            return found;
        }
        return firstEligible(current.points().headMap(position, false), ctx);
    }

    private Optional<Backend> firstEligible(Map<Long, Backend> part, RequestContext ctx) {
        for (Backend backend : part.values()) {
            if (backend.isAvailable() && !ctx.excludedBackendIds().contains(backend.id())) {
                return Optional.of(backend);
            }
        }
        return Optional.empty();
    }

    private Ring currentRing() {
        List<Backend> backends = registry.all();
        Ring existing = ring;
        // registry.all() returns a new list object only when backends were added or removed,
        // so a reference comparison is a cheap "did anything change?" check.
        if (existing != null && existing.source() == backends) {
            return existing;
        }
        Ring rebuilt = build(backends);
        ring = rebuilt;
        return rebuilt;
    }

    private Ring build(List<Backend> backends) {
        TreeMap<Long, Backend> points = new TreeMap<>();
        for (Backend backend : backends) {
            for (int i = 0; i < virtualNodes; i++) {
                // The url (not the generated id) names the point, so the same server keeps the same
                // positions even if it is removed and added again.
                points.put(hash(backend.url() + "#" + i), backend);
            }
        }
        return new Ring(backends, points);
    }

    /**
     * 64-bit FNV-1a followed by a murmur3-style mixing step. We cannot use String.hashCode():
     * it is only 32 bits and similar strings ("url#1", "url#2") give clustered values, which would
     * put a backend's virtual nodes next to each other and ruin the even spread.
     */
    static long hash(String text) {
        long h = 0xcbf29ce484222325L;
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
            h ^= (b & 0xff);
            h *= 0x100000001b3L;
        }
        h ^= (h >>> 33);
        h *= 0xff51afd7ed558ccdL;
        h ^= (h >>> 33);
        h *= 0xc4ceb9fe1a85ec53L;
        h ^= (h >>> 33);
        return h;
    }
}
