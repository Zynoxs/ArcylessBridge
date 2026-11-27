package br.com.arcyless.bridge;

import java.nio.file.Files;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.luckperms.api.LuckPerms;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

public final class PostAckReconciliationPaperTest extends JavaPlugin {
    @Override
    public void onEnable() {
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                verify();
            } catch (Exception | AssertionError failure) {
                getLogger().severe("RECONCILIATION_TEST_FAILED: " + failure.getClass().getSimpleName());
            } finally {
                Bukkit.getScheduler().runTask(this, Bukkit::shutdown);
            }
        });
    }

    private void verify() throws Exception {
        var lp = getServer().getServicesManager().load(LuckPerms.class);
        if (lp == null || getServer().getOnlineMode() || !"127.0.0.1".equals(getServer().getIp())) {
            throw new IllegalStateException("Requires isolated Paper and LuckPerms.");
        }
        lp.getGroupManager().createAndLoadGroup("vip").get(15, TimeUnit.SECONDS);
        var clock = Clock.systemUTC();
        var permissions = new LuckPermsDelivery(lp, false, clock);
        var player = permissions.resolve("ReconcilePlayer");
        var root = getDataFolder().toPath();
        var checkpoint = root.resolve("original-expiry");
        if (!Files.exists(checkpoint)) {
            var order = new DeliveryEngine.Order("post_ack_fixture", "vip_30d", "ReconcilePlayer");
            new DeliveryEngine(root.resolve("delivery"), clock, new DeliveryEngine.Store() {
                @Override public List<DeliveryEngine.Order> pending() { return List.of(order); }
                @Override public void acknowledge(String id) throws Exception {
                    if (!id.equals(order.id()) || permissions.currentExpiry(player) <= 0) {
                        throw new AssertionError("Expected saved permission before acknowledgement.");
                    }
                }
            }, permissions).poll();
            long expiry = permissions.currentExpiry(player);
            var users = lp.getUserManager();
            var user = users.loadUser(player).get(15, TimeUnit.SECONDS);
            user.data().clear(node -> node.getKey().equals("group.vip"));
            users.saveUser(user).get(15, TimeUnit.SECONDS);
            require(permissions.currentExpiry(player) == DeliveryEngine.NONE);
            DeliveryEngine.writeDurably(checkpoint, Long.toString(expiry));
            getLogger().info("POST_ACK_LOSS_PREPARED");
            return;
        }
        long expiry = Long.parseLong(Files.readString(checkpoint));
        require(permissions.currentExpiry(player) == DeliveryEngine.NONE);
        verifyDecision(permissions, clock, "revoked",
                new ReconciliationEngine.Decision(ReconciliationEngine.State.INACTIVE, null), null);
        require(permissions.currentExpiry(player) == DeliveryEngine.NONE);
        verifyDecision(permissions, clock, "expired", active(player, clock.instant().getEpochSecond() - 1),
                VipReconciliation.Result.EXPIRED);
        require(permissions.currentExpiry(player) == DeliveryEngine.NONE);
        verifyDecision(permissions, clock, "restore", active(player, expiry), VipReconciliation.Result.RESTORED);
        require(permissions.currentExpiry(player) == expiry);
        permissions.save(new DeliveryEngine.Grant(player, DeliveryEngine.PERMANENT));
        verifyDecision(permissions, clock, "permanent", active(player, expiry), VipReconciliation.Result.PRESENT);
        require(permissions.currentExpiry(player) == DeliveryEngine.PERMANENT);
        getLogger().info("POST_ACK_RECONCILIATION_PASSED");
    }

    private void verifyDecision(LuckPermsDelivery permissions, Clock clock, String scenario,
                                ReconciliationEngine.Decision decision, VipReconciliation.Result expected)
            throws Exception {
        var result = new VipReconciliation.Result[1];
        var engine = new ReconciliationEngine(getDataFolder().toPath().resolve(scenario),
                new ReconciliationEngine.Store() {
                    @Override public ReconciliationEngine.Decision claim(UUID operationId) { return decision; }
                    @Override public void complete(UUID operationId, VipReconciliation.Result outcome) {
                        result[0] = outcome;
                    }
                }, new VipReconciliation(clock, permissions));
        engine.poll();
        require(result[0] == expected);
    }

    private static ReconciliationEngine.Decision active(UUID uuid, long expiry) {
        return new ReconciliationEngine.Decision(ReconciliationEngine.State.ACTIVE,
                new DeliveryEngine.Grant(uuid, expiry));
    }

    private static void require(boolean condition) {
        if (!condition) throw new AssertionError("Unexpected persisted VIP state.");
    }
}
