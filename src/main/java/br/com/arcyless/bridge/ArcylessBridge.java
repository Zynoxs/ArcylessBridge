package br.com.arcyless.bridge;

import java.net.URI;
import java.time.Clock;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.luckperms.api.LuckPerms;
import org.bukkit.plugin.java.JavaPlugin;

public final class ArcylessBridge extends JavaPlugin {
    private ScheduledExecutorService worker;
    private ScheduledExecutorService identityWorker;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        LuckPerms luckPerms = getServer().getServicesManager().load(LuckPerms.class);
        if (luckPerms == null) {
            getLogger().severe("API do LuckPerms indisponível.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        boolean deliveryEnabled = getConfig().getBoolean("delivery-enabled");
        boolean reconciliationEnabled = getConfig().getBoolean("reconciliation-enabled");
        int version = getConfig().getInt("protocol-version", 1);
        if (version != 1 && version != 2) {
            getLogger().severe("Versão de protocolo inválida.");
            return;
        }
        AuthenticatedJavaRecipients recipients = null;
        if (version == 2) {
            if (reconciliationEnabled || getServer().getOnlineMode()
                    || !getServer().getPluginManager().isPluginEnabled("AuthMe")) {
                getLogger().severe("A entrega v2 exige Java offline com AuthMe e reconciliação v1 desativada.");
                return;
            }
            recipients = new AuthenticatedJavaRecipients(this, getDataFolder().toPath().resolve("verified-java"));
            getServer().getPluginManager().registerEvents(recipients, this);
            startIdentityPublishing(recipients);
        }
        if (deliveryEnabled && reconciliationEnabled) {
            getLogger().severe("Entregas v1 e reconciliação não podem usar o mesmo LuckPerms simultaneamente.");
            return;
        }
        if (!deliveryEnabled && !reconciliationEnabled) {
            getLogger().info("Entregas desativadas na configuração.");
            return;
        }

        Clock clock = Clock.systemUTC();
        BackgroundWork work;
        try {
            URI endpoint = URI.create(getConfig().getString("endpoint", ""));
            boolean staging = HttpDeliveryStore.isStaging(endpoint);
            if ((version == 2) != "/api/v2/delivery".equals(endpoint.getRawPath())
                    || "/api/v2/identities".equals(endpoint.getRawPath())) {
                throw new IllegalArgumentException("Delivery protocol does not match the endpoint.");
            }
            if (staging && !"127.0.0.1".equals(getServer().getIp())) {
                getLogger().severe("A fila de homologação exige um Paper isolado com server-ip=127.0.0.1.");
                return;
            }
            String tokenName = version == 2 ? "DELIVERY_TOKEN" : reconciliationEnabled
                    ? (staging ? "STAGING_RECONCILIATION_TOKEN" : "ARCYLESS_RECONCILIATION_TOKEN")
                    : (staging ? "STAGING_DELIVERY_TOKEN" : "ARCYLESS_DELIVERY_TOKEN");
            String token = System.getenv(tokenName);
            if (version == 1 && deliveryEnabled && !staging && (token == null || token.isBlank())) {
                token = getConfig().getString("delivery-token", "");
            }
            var store = new HttpDeliveryStore(endpoint, token);
            var permissions = new LuckPermsDelivery(luckPerms, getServer().getOnlineMode(), clock);
            if (version == 2) {
                var engine = new PaidDeliveryV2(getDataFolder().toPath().resolve("deliveries-v2"),
                        clock, store.paidDelivery(), recipients, permissions);
                work = engine::poll;
            } else if (reconciliationEnabled) {
                String journal = staging ? "staging-reconciliation" : "reconciliation";
                var engine = new ReconciliationEngine(getDataFolder().toPath().resolve(journal),
                        store.reconciliation(), new VipReconciliation(clock, permissions));
                work = engine::poll;
            } else {
                String journal = staging ? "staging-deliveries" : "deliveries";
                var engine = new DeliveryEngine(getDataFolder().toPath().resolve(journal), clock, store, permissions);
                work = engine::poll;
            }
        } catch (RuntimeException invalid) {
            getLogger().severe("Configuração de entrega inválida. Verifique o endpoint e o token.");
            return;
        }

        long delay = Math.clamp(getConfig().getLong("poll-seconds", 30), 10, 600);
        worker = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "ArcylessBridge-delivery");
            thread.setDaemon(true);
            return thread;
        });
        worker.scheduleWithFixedDelay(() -> {
            try {
                if (luckPerms.getGroupManager().getGroup(LuckPermsDelivery.GROUP) == null) {
                    if (reconciliationEnabled) {
                        throw new IllegalStateException("VIP group missing.");
                    }
                    luckPerms.getGroupManager().createAndLoadGroup(LuckPermsDelivery.GROUP).get(15, TimeUnit.SECONDS);
                }
                work.poll();
            } catch (InterruptedException stopping) {
                Thread.currentThread().interrupt();
            } catch (Exception failure) {
                getLogger().warning("Entrega pendente. Nova tentativa no próximo ciclo ("
                        + failure.getClass().getSimpleName() + ").");
            }
        }, 0, delay, TimeUnit.SECONDS);
    }

    @Override
    public void onDisable() {
        if (identityWorker != null) {
            identityWorker.shutdownNow();
        }
        if (worker != null) {
            worker.shutdownNow();
        }
    }

    private void startIdentityPublishing(AuthenticatedJavaRecipients recipients) {
        String token = System.getenv("BRIDGE_WRITE_TOKEN");
        if (token == null || token.isBlank()) {
            getLogger().warning("Envio de identidade aguarda BRIDGE_WRITE_TOKEN.");
            return;
        }
        final HttpDeliveryStore api;
        try {
            api = new HttpDeliveryStore(
                    URI.create("https://arcylessnetwork.vercel.app/api/v2/identities"), token);
        } catch (IllegalArgumentException invalid) {
            getLogger().warning("Credencial de identidade inválida.");
            return;
        }
        identityWorker = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "ArcylessBridge-identities");
            thread.setDaemon(true);
            return thread;
        });
        identityWorker.scheduleWithFixedDelay(() -> {
            try {
                recipients.publish(api);
            } catch (Exception failure) {
                getLogger().warning("Não foi possível ler a fila local de identidades.");
            }
        }, 0, 30, TimeUnit.SECONDS);
    }

    @FunctionalInterface
    private interface BackgroundWork {
        void poll() throws Exception;
    }
}
