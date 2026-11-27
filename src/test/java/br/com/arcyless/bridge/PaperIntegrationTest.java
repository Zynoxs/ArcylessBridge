package br.com.arcyless.bridge;

import java.time.Clock;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.node.NodeType;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

public final class PaperIntegrationTest extends JavaPlugin {
    @Override
    public void onEnable() {
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                verify();
                getLogger().info("PASS: isolated Paper/LuckPerms integration.");
            } catch (Exception | AssertionError failure) {
                getLogger().severe("FAIL: " + failure);
            } finally {
                Bukkit.getScheduler().runTask(this, Bukkit::shutdown);
            }
        });
    }

    private void verify() throws Exception {
        LuckPerms luckPerms = getServer().getServicesManager().load(LuckPerms.class);
        if (luckPerms == null || getServer().getOnlineMode()) {
            throw new AssertionError("Requires isolated offline-mode Paper with LuckPerms.");
        }
        luckPerms.getGroupManager().createAndLoadGroup("vip").get(15, TimeUnit.SECONDS);
        var permissions = new LuckPermsDelivery(luckPerms, false, Clock.systemUTC());
        UUID monthly = permissions.resolve("ArcylessMonthly");
        UUID lifetime = permissions.resolve("ArcylessForever");
        if (Bukkit.getPlayer(monthly) != null || Bukkit.getPlayer(lifetime) != null) {
            throw new AssertionError("Expected offline players.");
        }
        var store = new DeliveryEngine.Store() {
            @Override public List<DeliveryEngine.Order> pending() {
                return List.of(
                        new DeliveryEngine.Order("month", "vip_30d", "ArcylessMonthly"),
                        new DeliveryEngine.Order("forever", "vip_lifetime", "ArcylessForever"),
                        new DeliveryEngine.Order("later", "vip_30d", "ArcylessForever"));
            }
            @Override public void acknowledge(String id) throws Exception {
                long expires = permissions.currentExpiry(id.equals("month") ? monthly : lifetime);
                if (id.equals("month") ? expires < Clock.systemUTC().instant().plusSeconds(2_591_900).getEpochSecond()
                        : expires != DeliveryEngine.PERMANENT) {
                    throw new AssertionError("Incorrect LuckPerms membership before acknowledgement.");
                }
            }
        };
        new DeliveryEngine(getDataFolder().toPath(), Clock.systemUTC(), store, permissions).poll();
        verifyLostSave(luckPerms, permissions);
        UUID expiring = permissions.resolve("ShortExpiry");
        permissions.save(new DeliveryEngine.Grant(expiring, Clock.systemUTC().instant().plusSeconds(3).getEpochSecond()));
        var user = luckPerms.getUserManager().loadUser(expiring).get(15, TimeUnit.SECONDS);
        if (user.getNodes(NodeType.INHERITANCE).stream()
                .noneMatch(node -> node.getGroupName().equals("vip") && node.hasExpiry() && !node.hasExpired())) {
            throw new AssertionError("Temporary LuckPerms node was not active.");
        }
        Thread.sleep(4_000);
        if (user.getNodes(NodeType.INHERITANCE).stream()
                .anyMatch(node -> node.getGroupName().equals("vip") && !node.hasExpired())) {
            throw new AssertionError("LuckPerms node did not expire.");
        }
    }

    private void verifyLostSave(LuckPerms luckPerms, LuckPermsDelivery permissions) throws Exception {
        UUID player = permissions.resolve("RestoreOffline");
        long[] planned = {DeliveryEngine.NONE};
        var store = new DeliveryEngine.Store() {
            @Override public List<DeliveryEngine.Order> pending() {
                return List.of(new DeliveryEngine.Order("lost", "vip_30d", "RestoreOffline"));
            }

            @Override public void acknowledge(String id) throws Exception {
                long current = permissions.currentExpiry(player);
                if (planned[0] == DeliveryEngine.NONE) {
                    if (current <= 0) throw new AssertionError("Initial node missing.");
                    planned[0] = current;
                    var users = luckPerms.getUserManager();
                    var user = users.loadUser(player).get(15, TimeUnit.SECONDS);
                    user.data().clear(node -> node.getKey().equals("group.vip"));
                    users.saveUser(user).get(15, TimeUnit.SECONDS);
                    throw new IOException("Simulated H2 write loss and missing ACK.");
                }
                if (current != planned[0]) {
                    throw new AssertionError("Recovery did not restore the original expiry.");
                }
            }
        };
        var directory = getDataFolder().toPath().resolve("lost-save");
        try {
            new DeliveryEngine(directory, Clock.systemUTC(), store, permissions).poll();
            throw new AssertionError("Expected missing first ACK.");
        } catch (IOException expected) {
            if (planned[0] == DeliveryEngine.NONE || permissions.currentExpiry(player) != DeliveryEngine.NONE) {
                throw expected;
            }
        }
        new DeliveryEngine(directory, Clock.systemUTC(), store, permissions).poll();
        getLogger().info("PASS: lost grant restored at its original expiry using real LuckPerms.");
    }
}
