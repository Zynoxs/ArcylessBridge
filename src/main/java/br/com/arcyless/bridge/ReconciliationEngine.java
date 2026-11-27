package br.com.arcyless.bridge;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.UUID;

final class ReconciliationEngine {
    private static final Gson JSON = new Gson();
    enum State { ACTIVE, INACTIVE, IDLE, COMPLETED }

    record Decision(State state, DeliveryEngine.Grant grant) {
        Decision {
            Objects.requireNonNull(state);
            if ((state == State.ACTIVE) != (grant != null)
                    || (grant != null && (grant.uuid() == null || grant.expiresAt() < 0))) {
                throw new IllegalArgumentException("Invalid reconciliation decision.");
            }
        }
    }

    interface Store {
        // ACTIVE holds exclusive authority for the UUID until complete succeeds.
        Decision claim(UUID operationId) throws Exception;
        void complete(UUID operationId, VipReconciliation.Result result) throws Exception;
    }

    private record Operation(UUID id, DeliveryEngine.Grant grant) {}

    private final Path directory;
    private final Store store;
    private final VipReconciliation repair;

    ReconciliationEngine(Path directory, Store store, VipReconciliation repair) {
        this.directory = directory;
        this.store = store;
        this.repair = repair;
    }

    void poll() throws Exception {
        Files.createDirectories(directory);
        try (var file = FileChannel.open(directory.resolve("worker.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = file.tryLock()) {
            if (lock == null) {
                throw new IOException("Another reconciliation worker is active.");
            }
            Path pending = directory.resolve("operation");
            Operation operation;
            if (Files.exists(pending)) {
                operation = JSON.fromJson(Files.readString(pending), Operation.class);
                if (operation == null || operation.id() == null) {
                    throw new IOException("Invalid reconciliation journal.");
                }
            } else {
                operation = new Operation(UUID.randomUUID(), null);
                DeliveryEngine.writeDurably(pending, JSON.toJson(operation));
            }
            UUID id = operation.id();
            var decision = store.claim(id);
            if (decision.state() == State.ACTIVE) {
                var grant = decision.grant();
                if (operation.grant() == null) {
                    DeliveryEngine.writeDurably(pending, JSON.toJson(new Operation(id, grant)));
                } else if (!operation.grant().equals(grant)) {
                    throw new IOException("Authorized grant changed during reconciliation.");
                }
                // The server holds the reservation across the actual save, including retries.
                var outcome = repair.reconcile(grant.uuid(), (uuid, action) -> action.apply(grant));
                store.complete(id, outcome);
            } else if (operation.grant() != null && decision.state() != State.COMPLETED) {
                throw new IOException("The reconciliation reservation was lost.");
            }
            Files.delete(pending);
        }
    }
}
