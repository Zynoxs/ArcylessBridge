package br.com.arcyless.bridge;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

final class DeliveryEngine {
    private static final Gson JSON = new Gson();
    private static final Pattern ORDER_ID = Pattern.compile("[A-Za-z0-9_-]{1,100}");
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_]{3,16}");
    private static final Duration VIP_PERIOD = Duration.ofDays(30);
    static final long PERMANENT = 0;
    static final long NONE = -1;

    record Order(String id, String product, String minecraftUsername) {
        Order {
            if (id == null || !ORDER_ID.matcher(id).matches()
                    || minecraftUsername == null || !USERNAME.matcher(minecraftUsername).matches()
                    || !("vip_30d".equals(product) || "vip_lifetime".equals(product))) {
                throw new IllegalArgumentException("Invalid order.");
            }
        }
    }

    record Grant(UUID uuid, long expiresAt) {}
    private record Receipt(Order order, Grant grant, boolean saved) {}

    interface Store {
        List<Order> pending() throws Exception;
        void acknowledge(String id) throws Exception;
    }

    interface Permissions {
        UUID resolve(String username) throws Exception;
        long currentExpiry(UUID uuid) throws Exception;
        void save(Grant grant) throws Exception;
    }

    private final Path directory;
    private final Clock clock;
    private final Store store;
    private final Permissions permissions;

    DeliveryEngine(Path directory, Clock clock, Store store, Permissions permissions) {
        this.directory = directory;
        this.clock = clock;
        this.store = store;
        this.permissions = permissions;
    }

    void poll() throws Exception {
        Files.createDirectories(directory);
        try (var file = FileChannel.open(directory.resolve("worker.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = file.tryLock()) {
            if (lock == null) {
                throw new IOException("Another worker is active.");
            }
            // Finish a prepared operation before calculating another extension.
            Path active = directory.resolve("active");
            if (Files.exists(active)) {
                String id = Files.readString(active, StandardCharsets.UTF_8);
                Path path = receiptPath(id);
                if (Files.exists(path)) {
                    finish(read(path), true);
                }
                Files.delete(active);
            }
            for (Order order : store.pending()) {
                Path path = receiptPath(order.id());
                Receipt receipt;
                if (Files.exists(path)) {
                    receipt = read(path);
                    if (!receipt.order().equals(order)) {
                        throw new IOException("Order identity changed.");
                    }
                } else {
                    UUID uuid = Objects.requireNonNull(permissions.resolve(order.minecraftUsername()));
                    long current = permissions.currentExpiry(uuid);
                    long expiresAt = order.product().equals("vip_lifetime") || current == PERMANENT
                            ? PERMANENT
                            : Math.addExact(Math.max(clock.instant().getEpochSecond(), current),
                                    VIP_PERIOD.toSeconds());
                    receipt = new Receipt(order, new Grant(uuid, expiresAt), false);
                }
                // The pointer and the planned expiry both precede any LuckPerms write.
                writeDurably(active, order.id());
                if (!Files.exists(path)) {
                    writeDurably(path, JSON.toJson(receipt));
                }
                finish(receipt, false);
                Files.delete(active);
            }
        }
    }

    private void finish(Receipt receipt, boolean recovering) throws Exception {
        if (!receipt.saved()) {
            permissions.save(receipt.grant());
            Receipt saved = new Receipt(receipt.order(), receipt.grant(), true);
            writeDurably(receiptPath(receipt.order().id()), JSON.toJson(saved));
        } else if (recovering && needsRestore(receipt.grant())) {
            // The storage backend may lose a save that completed before an abrupt stop.
            // Replay the original absolute grant, never recalculate the duration.
            permissions.save(receipt.grant());
        }
        store.acknowledge(receipt.order().id());
    }

    private boolean needsRestore(Grant grant) throws Exception {
        long target = grant.expiresAt();
        if (target != PERMANENT && target <= clock.instant().getEpochSecond()) {
            return false;
        }
        long current = permissions.currentExpiry(grant.uuid());
        return current != PERMANENT && (target == PERMANENT || current < target);
    }

    private Path receiptPath(String id) {
        if (!ORDER_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("Invalid receipt ID.");
        }
        try {
            // Preserve case-distinct IDs even on a case-insensitive volume.
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(id.getBytes(StandardCharsets.UTF_8));
            return directory.resolve(HexFormat.of().formatHex(digest) + ".json");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private Receipt read(Path path) throws IOException {
        Receipt receipt = JSON.fromJson(Files.readString(path, StandardCharsets.UTF_8), Receipt.class);
        if (receipt == null || receipt.order() == null || receipt.grant() == null
                || receipt.grant().uuid() == null || receipt.grant().expiresAt() < PERMANENT
                || !path.equals(receiptPath(receipt.order().id()))) {
            throw new IOException("Invalid receipt.");
        }
        return receipt;
    }

    static void writeDurably(Path target, String text) throws IOException {
        Path directory = target.getParent();
        Path temporary = Files.createTempFile(directory, ".write-", ".tmp");
        try {
            ByteBuffer bytes = StandardCharsets.UTF_8.encode(text);
            try (FileChannel file = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                while (bytes.hasRemaining()) {
                    file.write(bytes);
                }
                file.force(true);
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                try (FileChannel parent = FileChannel.open(directory, StandardOpenOption.READ)) {
                    parent.force(true);
                }
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
