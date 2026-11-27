package br.com.arcyless.bridge;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.model.user.User;
import net.luckperms.api.node.NodeType;
import net.luckperms.api.node.types.InheritanceNode;

final class LuckPermsDelivery implements DeliveryEngine.Permissions {
    static final String GROUP = "vip";
    private final LuckPerms luckPerms;
    private final boolean onlineMode;
    private final Clock clock;

    LuckPermsDelivery(LuckPerms luckPerms, boolean onlineMode, Clock clock) {
        this.luckPerms = luckPerms;
        this.onlineMode = onlineMode;
        this.clock = clock;
    }

    static UUID offlineUuid(String username) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public UUID resolve(String username) throws Exception {
        var manager = luckPerms.getUserManager();
        UUID known = manager.lookupUniqueId(username).get(15, TimeUnit.SECONDS);
        if (!onlineMode) {
            UUID expected = offlineUuid(username);
            if (known != null && !known.equals(expected)) {
                throw new IllegalStateException("Offline identity does not match the exact nickname.");
            }
            return expected;
        }
        if (known == null) {
            throw new IllegalStateException("Online-mode identity is not yet recorded in LuckPerms.");
        }
        return known;
    }

    @Override
    public long currentExpiry(UUID uuid) throws Exception {
        return expiry(globalVipNodes(load(uuid)));
    }

    @Override
    public void save(DeliveryEngine.Grant grant) throws Exception {
        if (luckPerms.getGroupManager().getGroup(GROUP) == null) {
            throw new IllegalStateException("VIP group is missing.");
        }
        User user = load(grant.uuid());
        List<InheritanceNode> nodes = globalVipNodes(user);
        long current = expiry(nodes);
        if (current != DeliveryEngine.PERMANENT
                && (grant.expiresAt() == DeliveryEngine.PERMANENT || grant.expiresAt() > current)
                && (grant.expiresAt() == DeliveryEngine.PERMANENT
                    || grant.expiresAt() > clock.instant().getEpochSecond())) {
            var builder = InheritanceNode.builder(GROUP);
            if (grant.expiresAt() != DeliveryEngine.PERMANENT) {
                builder.expiry(Instant.ofEpochSecond(grant.expiresAt()));
            }
            nodes.forEach(user.data()::remove);
            user.data().add(builder.build());
        }
        // Save even when the node already exists, as a previous save may have failed.
        luckPerms.getUserManager().saveUser(user).join();
    }

    private User load(UUID uuid) throws Exception {
        return luckPerms.getUserManager().loadUser(uuid).get(15, TimeUnit.SECONDS);
    }

    private static List<InheritanceNode> globalVipNodes(User user) {
        return user.getNodes(NodeType.INHERITANCE).stream()
                .filter(node -> node.getValue() && node.getContexts().isEmpty()
                        && node.getGroupName().equals(GROUP))
                .toList();
    }

    private static long expiry(List<InheritanceNode> nodes) {
        long latest = DeliveryEngine.NONE;
        for (var node : nodes) {
            Instant expiry = node.getExpiry();
            if (expiry == null) {
                return DeliveryEngine.PERMANENT;
            }
            latest = Math.max(latest, expiry.getEpochSecond());
        }
        return latest;
    }
}
