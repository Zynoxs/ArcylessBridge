package br.com.arcyless.bridge;

import java.io.IOException;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.luckperms.api.LuckPerms;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

public final class ReconciliationRacePaperTest extends JavaPlugin {
    @Override
    public void onEnable() {
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                verify();
                getLogger().info("RECONCILIATION_RACE_PASSED");
            } catch (Exception | AssertionError failure) {
                getLogger().severe("RECONCILIATION_RACE_FAILED: " + failure.getMessage());
            } finally {
                Bukkit.getScheduler().runTask(this, Bukkit::shutdown);
            }
        });
    }

    private void verify() throws Exception {
        var lp = getServer().getServicesManager().load(LuckPerms.class);
        require(lp != null && !getServer().getOnlineMode() && "127.0.0.1".equals(getServer().getIp()));
        lp.getGroupManager().createAndLoadGroup("vip").get(15, TimeUnit.SECONDS);
        Clock clock = Clock.systemUTC();
        var live = new LuckPermsDelivery(lp, false, clock);
        UUID player = live.resolve("RaceFixture");
        long expiry = clock.instant().plusSeconds(600).getEpochSecond();
        var target = new DeliveryEngine.Grant(player, expiry);
        var saveStarted = new CountDownLatch(1);
        var allowSave = new CountDownLatch(1);
        var operation = new AtomicReference<UUID>();
        var authorization = new ReconciliationEngine.Store() {
            private boolean revocationPending;
            private boolean revoked;

            @Override
            public synchronized ReconciliationEngine.Decision claim(UUID id) throws IOException {
                if (revoked) {
                    return new ReconciliationEngine.Decision(id.equals(operation.get())
                            ? ReconciliationEngine.State.COMPLETED : ReconciliationEngine.State.INACTIVE, null);
                }
                UUID owner = operation.get();
                if (owner == null) {
                    operation.set(id);
                } else if (!owner.equals(id)) {
                    throw new IOException("Conflict while the original executor holds the reservation.");
                }
                return new ReconciliationEngine.Decision(ReconciliationEngine.State.ACTIVE, target);
            }

            synchronized void requestRevocation() {
                require(operation.get() != null && !revoked);
                revocationPending = true;
            }

            @Override
            public synchronized void complete(UUID id, VipReconciliation.Result outcome) throws Exception {
                require(id.equals(operation.get()) && revocationPending && !revoked);
                require(outcome == VipReconciliation.Result.RESTORED && live.currentExpiry(player) == expiry);
                var users = lp.getUserManager();
                var user = users.loadUser(player).get(15, TimeUnit.SECONDS);
                user.data().clear(node -> node.getKey().equals("group.vip"));
                users.saveUser(user).get(15, TimeUnit.SECONDS);
                revoked = true;
            }
        };
        var pausedPermissions = new DeliveryEngine.Permissions() {
            @Override public UUID resolve(String username) { throw new UnsupportedOperationException(); }
            @Override public long currentExpiry(UUID uuid) throws Exception { return live.currentExpiry(uuid); }
            @Override public void save(DeliveryEngine.Grant grant) throws Exception {
                saveStarted.countDown();
                if (!allowSave.await(15, TimeUnit.SECONDS)) throw new IOException("Test barrier timed out.");
                live.save(grant);
            }
        };
        var engine = new ReconciliationEngine(getDataFolder().toPath().resolve("original"),
                authorization, new VipReconciliation(clock, pausedPermissions));
        var restore = CompletableFuture.runAsync(() -> {
            try {
                engine.poll();
            } catch (Exception e) {
                throw new java.util.concurrent.CompletionException(e);
            }
        });
        try {
            require(saveStarted.await(15, TimeUnit.SECONDS));
            authorization.requestRevocation();
            require(live.currentExpiry(player) == DeliveryEngine.NONE);
            require(authorization.claim(operation.get()).state() == ReconciliationEngine.State.ACTIVE);
            try {
                authorization.claim(UUID.randomUUID());
                throw new AssertionError("A second executor acquired the same player during revocation.");
            } catch (IOException expected) {
                // The mock backend must defer the second executor.
            }
        } finally {
            allowSave.countDown();
        }
        restore.get(25, TimeUnit.SECONDS);
        require(live.currentExpiry(player) == DeliveryEngine.NONE);
        require(authorization.claim(operation.get()).state() == ReconciliationEngine.State.COMPLETED);
        new ReconciliationEngine(getDataFolder().toPath().resolve("after-revocation"),
                authorization, new VipReconciliation(clock, live)).poll();
        require(live.currentExpiry(player) == DeliveryEngine.NONE);
    }

    private static void require(boolean condition) {
        if (!condition) throw new AssertionError("Unexpected ordering of restore and revocation.");
    }
}
