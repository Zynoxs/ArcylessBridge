package br.com.arcyless.bridge;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

final class PaidDeliveryV2 {
    private static final Gson JSON = new Gson();
    private static final long WRITE_WINDOW = Duration.ofSeconds(75).toNanos();
    private static final long ACK_WINDOW = Duration.ofSeconds(105).toNanos();

    record Plan(UUID orderId, UUID playerUuid, String product, long expiresAt) {
        Plan {
            Objects.requireNonNull(orderId);
            Objects.requireNonNull(playerUuid);
            boolean valid = "vip_30d".equals(product) && expiresAt > 0
                    || "vip_lifetime".equals(product) && expiresAt == DeliveryEngine.PERMANENT;
            if (!valid) {
                throw new IllegalArgumentException("Invalid paid delivery grant.");
            }
        }
    }

    record Claim(Plan plan, UUID leaseId) {}

    interface Store {
        Claim claim() throws Exception;
        boolean acknowledge(Claim claim) throws Exception;
    }

    interface Recipients {
        String authenticatedName(UUID playerUuid) throws IOException;
    }

    private final Path directory;
    private final Clock clock;
    private final Store store;
    private final Recipients recipients;
    private final DeliveryEngine.Permissions permissions;

    PaidDeliveryV2(Path directory, Clock clock, Store store,
                   Recipients recipients, DeliveryEngine.Permissions permissions) {
        this.directory = directory;
        this.clock = clock;
        this.store = store;
        this.recipients = recipients;
        this.permissions = permissions;
    }

    void poll() throws Exception {
        Files.createDirectories(directory);
        try (var file = FileChannel.open(directory.resolve("worker.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE); var lock = file.tryLock()) {
            if (lock == null) {
                throw new IOException("Another worker is active.");
            }
            long started = System.nanoTime();
            Claim claim = store.claim();
            if (claim == null) {
                return;
            }
            Plan plan = claim.plan();
            String nickname = recipients.authenticatedName(plan.playerUuid());
            if (nickname == null || !plan.playerUuid().equals(permissions.resolve(nickname))) {
                throw new IOException("Paid recipient was not verified by AuthMe.");
            }
            Path receipt = directory.resolve(plan.orderId() + ".json");
            if (Files.exists(receipt)) {
                if (!plan.equals(JSON.fromJson(Files.readString(receipt), Plan.class))) {
                    throw new IOException("Paid grant changed after the first authorized claim.");
                }
            } else {
                DeliveryEngine.writeDurably(receipt, JSON.toJson(plan));
            }
            // An old receipt never authorizes a write. Always wait for a fresh claim.
            if (System.nanoTime() - started >= WRITE_WINDOW || expired(plan)) {
                throw new IOException("The paid grant or its write window expired.");
            }
            permissions.save(new DeliveryEngine.Grant(plan.playerUuid(), plan.expiresAt()));
            if (System.nanoTime() - started >= ACK_WINDOW || expired(plan) || !store.acknowledge(claim)) {
                throw new IOException("Delivery is awaiting a new claim or a valid ACK.");
            }
        }
    }

    private boolean expired(Plan plan) {
        return plan.expiresAt() != DeliveryEngine.PERMANENT
                && plan.expiresAt() <= clock.instant().getEpochSecond();
    }
}
