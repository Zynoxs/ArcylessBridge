package br.com.arcyless.bridge;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class DeliveryEngineTest {
    private static final long MONTH = Duration.ofDays(30).toSeconds();
    private static final String PLAYER = "BridgeOffline";

    public static void main(String[] args) throws Exception {
        var clock = new TestClock();
        var directory = Files.createTempDirectory("arcyless-test-");
        var store = new Store();
        var permissions = new Permissions(clock);
        var engine = new DeliveryEngine(directory, clock, store, permissions);
        UUID player = LuckPermsDelivery.offlineUuid(PLAYER);
        long start = clock.instant().getEpochSecond();
        check(!player.equals(LuckPermsDelivery.offlineUuid(PLAYER.toLowerCase())), "Exact-case offline UUID");
        check(player.version() == 3, "Offline UUID uses Minecraft's name UUID");

        var first = new DeliveryEngine.Order("order_1", "vip_30d", PLAYER);
        store.orders = List.of(first, first);
        store.assertSaved = () -> check(permissions.expiry(player) != DeliveryEngine.NONE, "Save before POST");
        engine.poll();
        check(permissions.expiry(player) == start + MONTH, "First purchase grants thirty days");
        check(permissions.writes == 1, "Duplicate purchase must not be saved twice");

        var second = new DeliveryEngine.Order("order_2", "vip_30d", PLAYER);
        store.orders = List.of(second);
        permissions.failAfterWriting = true;
        expectFailure(engine::poll);
        check(!store.acknowledgements.contains("order_2"), "A failed save is never acknowledged");
        clock.now = clock.now.plusSeconds(10);
        engine = new DeliveryEngine(directory, clock, store, permissions);
        engine.poll();
        check(permissions.expiry(player) == start + 2 * MONTH, "Restart reuses original expiry");

        var third = new DeliveryEngine.Order("order_3", "vip_30d", PLAYER);
        store.orders = List.of(third);
        store.failPost = true;
        expectFailure(engine::poll);
        int writes = permissions.writes;
        store.failPost = false;
        engine = new DeliveryEngine(directory, clock, store, permissions);
        engine.poll();
        check(permissions.writes == writes, "Retry after failed POST only acknowledges");

        var lost = new DeliveryEngine.Order("order_lost", "vip_30d", PLAYER);
        store.orders = List.of(lost);
        store.failPost = true;
        expectFailure(engine::poll);
        long planned = permissions.expiry(player);
        permissions.grants.remove(player);
        clock.now = clock.now.plusSeconds(10);
        store.failPost = false;
        engine = new DeliveryEngine(directory, clock, store, permissions);
        engine.poll();
        check(permissions.expiry(player) == planned, "Recovery restores a lost save at the same expiry");
        writes = permissions.writes;

        store.failGet = true;
        expectFailure(engine::poll);
        check(permissions.writes == writes, "API outage leaves permissions unchanged");
        store.failGet = false;
        clock.now = Instant.ofEpochSecond(planned);
        check(permissions.expiry(player) == DeliveryEngine.NONE, "Temporary VIP expires in the simulated backend");

        store.orders = List.of(new DeliveryEngine.Order("order_4", "vip_lifetime", PLAYER),
                new DeliveryEngine.Order("order_5", "vip_30d", PLAYER));
        engine.poll();
        check(permissions.expiry(player) == DeliveryEngine.PERMANENT, "Temporary cannot replace permanent VIP");

        check(HttpDeliveryStore.parsePending("""
                {"contractVersion":"1","orders":[
                  {"id":"example_1","product":"vip_30d","minecraftUsername":"BridgeOffline"}
                ]}
                """).size() == 1, "Valid GET response");
        expectFailure(() -> HttpDeliveryStore.parsePending("{\"contractVersion\":\"2\",\"orders\":[]}"));
        expectFailure(() -> HttpDeliveryStore.parsePending("""
                {"contractVersion":"1","orders":[
                  {"id":"example_1","product":"op","minecraftUsername":"BridgeOffline"}
                ]}
                """));
        expectFailure(() -> new DeliveryEngine.Order("../escape", "vip_30d", PLAYER));
        String testToken = UUID.randomUUID().toString();
        expectFailure(() -> new HttpDeliveryStore(java.net.URI.create("http://localhost/api/delivery"), testToken));
        expectFailure(() -> new HttpDeliveryStore(java.net.URI.create("https://localhost/api/staging/other"), testToken));
        System.out.println("PASS: temporary, permanent, offline UUID, duplicates, restart after save, "
                + "lost save restoration, POST retry, API outage, expiry, permanent preservation and input checks.");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void expectFailure(Attempt attempt) throws Exception {
        try {
            attempt.run();
        } catch (IOException | IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Expected failure");
    }

    private interface Attempt {
        void run() throws Exception;
    }

    private static final class TestClock extends Clock {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }

    private static final class Store implements DeliveryEngine.Store {
        final List<String> acknowledgements = new ArrayList<>();
        List<DeliveryEngine.Order> orders = List.of();
        boolean failGet;
        boolean failPost;
        Runnable assertSaved = () -> {};

        @Override
        public List<DeliveryEngine.Order> pending() throws IOException {
            if (failGet) throw new IOException("GET offline");
            return orders;
        }

        @Override
        public void acknowledge(String id) throws IOException {
            assertSaved.run();
            if (failPost) throw new IOException("POST offline");
            acknowledgements.add(id);
        }
    }

    private static final class Permissions implements DeliveryEngine.Permissions {
        final Clock clock;
        final Map<UUID, Long> grants = new HashMap<>();
        boolean failAfterWriting;
        int writes;

        Permissions(Clock clock) {
            this.clock = clock;
        }

        long expiry(UUID player) {
            long grant = grants.getOrDefault(player, DeliveryEngine.NONE);
            return grant == DeliveryEngine.PERMANENT || grant > clock.instant().getEpochSecond()
                    ? grant : DeliveryEngine.NONE;
        }

        @Override public UUID resolve(String username) { return LuckPermsDelivery.offlineUuid(username); }
        @Override public long currentExpiry(UUID uuid) { return expiry(uuid); }

        @Override
        public void save(DeliveryEngine.Grant grant) throws IOException {
            writes++;
            long current = expiry(grant.uuid());
            if (current != DeliveryEngine.PERMANENT
                    && (grant.expiresAt() == DeliveryEngine.PERMANENT || grant.expiresAt() > current)) {
                grants.put(grant.uuid(), grant.expiresAt());
            }
            if (failAfterWriting) {
                failAfterWriting = false;
                throw new IOException("Storage wrote before the operation failed");
            }
        }
    }
}
