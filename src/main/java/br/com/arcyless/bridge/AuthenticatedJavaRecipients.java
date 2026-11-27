package br.com.arcyless.bridge;

import fr.xephi.authme.events.LoginEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.HashSet;
import java.util.Set;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

final class AuthenticatedJavaRecipients implements PaidDeliveryV2.Recipients, Listener {
    private final JavaPlugin plugin;
    private final Path directory;
    private final Set<UUID> published = new HashSet<>();

    AuthenticatedJavaRecipients(JavaPlugin plugin, Path directory) {
        this.plugin = plugin;
        this.directory = directory;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void authenticated(LoginEvent event) {
        var player = event.getPlayer();
        String nickname = player.getName();
        UUID uuid = player.getUniqueId();
        if (!matches(uuid, nickname)) {
            return;
        }
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                Files.createDirectories(directory);
                Path path = directory.resolve(uuid + ".txt");
                if (!Files.exists(path)) {
                    DeliveryEngine.writeDurably(path, nickname);
                }
            } catch (IOException error) {
                plugin.getLogger().warning("Não foi possível registrar o destinatário autenticado.");
            }
        });
    }

    @Override
    public String authenticatedName(UUID uuid) throws IOException {
        Path path = directory.resolve(uuid + ".txt");
        if (!Files.exists(path)) {
            return null;
        }
        String nickname = Files.readString(path);
        return matches(uuid, nickname) ? nickname : null;
    }

    void publish(HttpDeliveryStore endpoint) throws IOException {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (var files = Files.newDirectoryStream(directory, "*.txt")) {
            for (Path entry : files) {
                String file = entry.getFileName().toString();
                UUID uuid;
                try {
                    uuid = UUID.fromString(file.substring(0, file.length() - 4));
                } catch (IllegalArgumentException invalid) {
                    continue;
                }
                if (published.contains(uuid)) {
                    continue;
                }
                String nickname = authenticatedName(uuid);
                if (nickname == null) {
                    continue;
                }
                try {
                    var reply = endpoint.registerJavaIdentity(uuid, nickname);
                    if (reply.has("status") && "registered".equals(reply.get("status").getAsString())
                            && reply.has("playerUuid") && uuid.toString().equals(reply.get("playerUuid").getAsString())) {
                        published.add(uuid);
                        plugin.getLogger().info("Identidade de " + nickname
                                + " HTTP 200 {\"status\":\"registered\",\"playerUuid\":\"" + uuid + "\"}");
                    } else {
                        plugin.getLogger().warning("Resposta de identidade HTTP 200 sem registro confirmado.");
                    }
                } catch (InterruptedException stopping) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception failure) {
                    String message = failure.getMessage();
                    String detail = message != null && message.matches("Delivery endpoint returned HTTP [0-9]{3}\\.")
                            ? message : failure.getClass().getSimpleName();
                    plugin.getLogger().warning("Envio de identidade pendente (" + detail + ").");
                }
            }
        }
    }

    private static boolean matches(UUID uuid, String nickname) {
        return nickname.matches("[A-Za-z0-9_]{3,16}") && LuckPermsDelivery.offlineUuid(nickname).equals(uuid);
    }
}
