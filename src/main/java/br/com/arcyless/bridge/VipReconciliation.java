package br.com.arcyless.bridge;

import java.time.Clock;
import java.util.UUID;

/**
 * Repairs a missing VIP only under a current authorization from the owner of the entitlement.
 * A delivery receipt alone grants no authority to restore a node after acknowledgement.
 */
final class VipReconciliation {
    enum Result { INACTIVE, EXPIRED, PRESENT, RESTORED }

    @FunctionalInterface
    interface Repair {
        Result apply(DeliveryEngine.Grant grant) throws Exception;
    }

    @FunctionalInterface
    interface Authority {
        /**
         * Run repair with the current effective grant for this UUID, or return INACTIVE.
         * Serialize repair with cancellation, revocation, and other writes through the end
         * of the LuckPerms save. Fail closed when current state or exclusivity is uncertain.
         */
        Result withActiveGrant(UUID uuid, Repair repair) throws Exception;
    }

    private final Clock clock;
    private final DeliveryEngine.Permissions permissions;

    VipReconciliation(Clock clock, DeliveryEngine.Permissions permissions) {
        this.clock = clock;
        this.permissions = permissions;
    }

    Result reconcile(UUID player, Authority authority) throws Exception {
        return authority.withActiveGrant(player, grant -> {
            if (!player.equals(grant.uuid()) || grant.expiresAt() < DeliveryEngine.PERMANENT) {
                throw new IllegalArgumentException("Invalid authoritative grant.");
            }
            long target = grant.expiresAt();
            if (expired(target)) {
                return Result.EXPIRED;
            }
            long current = permissions.currentExpiry(player);
            if (current == DeliveryEngine.PERMANENT
                    || (target != DeliveryEngine.PERMANENT && current >= target)) {
                return Result.PRESENT;
            }
            if (expired(target)) {
                return Result.EXPIRED;
            }
            permissions.save(grant);
            return Result.RESTORED;
        });
    }

    private boolean expired(long target) {
        return target != DeliveryEngine.PERMANENT && target <= clock.instant().getEpochSecond();
    }
}
