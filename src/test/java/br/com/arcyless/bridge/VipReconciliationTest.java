package br.com.arcyless.bridge;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

public final class VipReconciliationTest {
    public static void main(String[] args) throws Exception {
        var now = Instant.parse("2026-11-19T18:00:00Z");
        var uuid = UUID.fromString("12345678-1234-4321-8765-000000000001");
        var other = UUID.fromString("12345678-1234-4321-8765-000000000002");
        var permissions = new TestPermissions();
        var recovery = new VipReconciliation(Clock.fixed(now, ZoneOffset.UTC), permissions);
        long expiry = now.plusSeconds(900).getEpochSecond();
        var monthly = new DeliveryEngine.Grant(uuid, expiry);
        var permanent = new DeliveryEngine.Grant(uuid, DeliveryEngine.PERMANENT);
        VipReconciliation.Authority activeMonthly = (player, repair) -> repair.apply(monthly);

        require(recovery.reconcile(uuid, (player, repair) -> VipReconciliation.Result.INACTIVE)
                == VipReconciliation.Result.INACTIVE && permissions.writes == 0, "Revoked VIP stays absent");
        require(recovery.reconcile(uuid, (player, repair) ->
                repair.apply(new DeliveryEngine.Grant(uuid, now.getEpochSecond())))
                == VipReconciliation.Result.EXPIRED && permissions.writes == 0, "Expired VIP stays absent");
        try {
            recovery.reconcile(uuid, (player, repair) -> { throw new IOException("Authority unavailable"); });
            throw new AssertionError("Unavailable authority was accepted");
        } catch (IOException expected) {
            require(permissions.writes == 0, "Unavailable authority cannot write");
        }
        try {
            recovery.reconcile(uuid, (player, repair) -> repair.apply(new DeliveryEngine.Grant(other, expiry)));
            throw new AssertionError("Mismatched UUID was accepted");
        } catch (IllegalArgumentException expected) {
            require(permissions.writes == 0, "Other UUID cannot be written");
        }
        require(recovery.reconcile(uuid, activeMonthly) == VipReconciliation.Result.RESTORED
                && permissions.expiry == expiry, "Restore the exact absolute expiry");
        require(recovery.reconcile(uuid, activeMonthly) == VipReconciliation.Result.PRESENT
                && permissions.writes == 1, "Repeated recovery is idempotent");
        permissions.expiry = expiry + 600;
        require(recovery.reconcile(uuid, activeMonthly) == VipReconciliation.Result.PRESENT
                && permissions.expiry == expiry + 600, "Preserve a later expiry");
        require(recovery.reconcile(uuid, (player, repair) -> repair.apply(permanent))
                == VipReconciliation.Result.RESTORED, "Restore permanent entitlement");
        require(recovery.reconcile(uuid, activeMonthly) == VipReconciliation.Result.PRESENT
                && permissions.expiry == DeliveryEngine.PERMANENT, "Do not downgrade permanent");
        System.out.println("PASS: authoritative recovery, exact expiry, repeats, expired/revoked VIP, UUID, outage and permanent.");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static final class TestPermissions implements DeliveryEngine.Permissions {
        long expiry = DeliveryEngine.NONE;
        int writes;

        @Override public UUID resolve(String username) { throw new UnsupportedOperationException(); }
        @Override public long currentExpiry(UUID uuid) { return expiry; }
        @Override public void save(DeliveryEngine.Grant grant) {
            expiry = grant.expiresAt();
            writes++;
        }
    }
}
