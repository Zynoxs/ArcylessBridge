package br.com.arcyless.bridge;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

public final class ReconciliationEngineTest {
    public static void main(String[] args) throws Exception {
        var directory = Files.createTempDirectory("arcyless-reconcile-");
        Clock clock = Clock.fixed(Instant.parse("2026-11-19T18:00:00Z"), ZoneOffset.UTC);
        UUID uuid = UUID.randomUUID();
        long expiry = clock.instant().plusSeconds(600).getEpochSecond();
        var grant = new DeliveryEngine.Grant(uuid, expiry);
        var memory = new DeliveryEngine.Permissions() {
            long current = DeliveryEngine.NONE;
            int writes;
            public UUID resolve(String name) { throw new UnsupportedOperationException(); }
            public long currentExpiry(UUID user) { return current; }
            public void save(DeliveryEngine.Grant value) { writes++; current = value.expiresAt(); }
        };
        var store = new ReconciliationEngine.Store() {
            UUID firstOperation;
            DeliveryEngine.Grant remoteGrant = grant;
            ReconciliationEngine.State state = ReconciliationEngine.State.ACTIVE;
            boolean failed = true;
            public ReconciliationEngine.Decision claim(UUID id) {
                if (firstOperation == null) firstOperation = id;
                require(firstOperation.equals(id), "Pending operation ID survived restart");
                return new ReconciliationEngine.Decision(state,
                        state == ReconciliationEngine.State.ACTIVE ? remoteGrant : null);
            }
            public void complete(UUID id, VipReconciliation.Result result) throws IOException {
                require(id.equals(firstOperation), "Completion must match claim");
                require(memory.current == expiry, "The original expiry was saved before completion");
                if (failed) throw new IOException("Lost completion response");
            }
        };
        var repair = new VipReconciliation(clock, memory);
        var engine = new ReconciliationEngine(directory, store, repair);
        fails(engine);
        require(Files.exists(directory.resolve("operation")), "Ambiguous completion leaves durable operation");
        store.remoteGrant = new DeliveryEngine.Grant(uuid, expiry + 100);
        fails(new ReconciliationEngine(directory, store, repair));
        require(memory.writes == 1, "Changed plan must not be applied");
        store.remoteGrant = grant;
        store.state = ReconciliationEngine.State.INACTIVE;
        fails(new ReconciliationEngine(directory, store, repair));
        require(memory.writes == 1, "Lost reservation must not be replayed");

        // Pending server reservation and a permission write lost by the database.
        store.state = ReconciliationEngine.State.ACTIVE;
        store.failed = false;
        memory.current = DeliveryEngine.NONE;
        new ReconciliationEngine(directory, store, repair).poll();
        require(memory.current == expiry && memory.writes == 2
                && !Files.exists(directory.resolve("operation")), "Restore at the same expiry, then release");

        // A remote completion that committed before its response was lost.
        store.firstOperation = null;
        store.failed = true;
        fails(new ReconciliationEngine(directory, store, repair));
        store.state = ReconciliationEngine.State.COMPLETED;
        memory.current = DeliveryEngine.NONE;
        new ReconciliationEngine(directory, store, repair).poll();
        require(memory.writes == 2 && !Files.exists(directory.resolve("operation")),
                "Completed operation must not replay a possibly revoked grant");
        System.out.println("PASS: durable reconciliation, immutable intent, reservation loss and idempotent completion.");
    }

    private static void fails(ReconciliationEngine engine) throws Exception {
        try {
            engine.poll();
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Expected a failed poll.");
    }

    private static void require(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
    }
}
