package br.com.arcyless.bridge;

import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

public final class HttpsDeliveryTest {
    public static void main(String[] args) throws Exception {
        char[] password = args[1].toCharArray();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(Path.of(args[0]))) {
            keys.load(input, password);
        }
        var keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, password);
        var trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagers.init(keys);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keyManagers.getKeyManagers(), trustManagers.getTrustManagers(), null);
        SSLContext.setDefault(tls);

        String secret = UUID.randomUUID().toString();
        String path = args[2];
        UUID operation = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        String reconciliation = path.replaceFirst("/delivery$", "/reconciliation/");
        var server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new AtomicInteger();
        server.setHttpsConfigurator(new HttpsConfigurator(tls));
        server.createContext(path, exchange -> {
            try (exchange) {
                if (!("Bearer " + secret).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    reply(exchange, 401, "{}");
                    return;
                }
                switch (requests.incrementAndGet()) {
                    case 1 -> reply(exchange, 200, """
                            {"contractVersion":"1","orders":[
                              {"id":"tls_1","product":"vip_30d","minecraftUsername":"BridgeOffline"}
                            ]}
                            """);
                    case 2 -> {
                        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                        var expected = JsonParser.parseString("""
                                {"contractVersion":"1","id":"tls_1"}
                                """);
                        if (!exchange.getRequestMethod().equals("POST")
                                || !expected.equals(JsonParser.parseString(body))) {
                            reply(exchange, 400, "{}");
                        } else {
                            reply(exchange, 200, """
                                    {"contractVersion":"1","id":"tls_1","status":"delivered"}
                                    """);
                        }
                    }
                    case 3 -> {
                        exchange.getResponseHeaders().set("Location", "/wrong");
                        reply(exchange, 302, "{}");
                    }
                    case 4 -> reply(exchange, 503, "{}");
                    case 5 -> reply(exchange, 200, """
                            {"contractVersion":"1","id":"wrong_id","status":"delivered"}
                            """);
                    default -> reply(exchange, 200, "x".repeat(65_537));
                }
            }
        });
        server.createContext("/wrong", exchange -> {
            try (exchange) {
                requests.addAndGet(100);
                reply(exchange, 200, "{}");
            }
        });
        server.createContext(reconciliation + "claim", exchange -> {
            try (exchange) {
                if (validPost(exchange, secret, """
                        {"contractVersion":"1","operationId":"%s"}
                        """.formatted(operation))) {
                    reply(exchange, 200, """
                            {"contractVersion":"1","operationId":"%s","status":"active",
                             "playerUuid":"%s","expiresAt":1797700000}
                            """.formatted(operation, player));
                }
            }
        });
        server.createContext(reconciliation + "complete", exchange -> {
            try (exchange) {
                if (validPost(exchange, secret, """
                        {"contractVersion":"1","operationId":"%s","outcome":"restored"}
                        """.formatted(operation))) {
                    reply(exchange, 200, """
                            {"contractVersion":"1","operationId":"%s","status":"completed"}
                            """.formatted(operation));
                }
            }
        });
        server.start();
        try {
            var endpoint = URI.create("https://127.0.0.1:" + server.getAddress().getPort() + path);
            var client = new HttpDeliveryStore(endpoint, secret);
            if (!client.pending().getFirst().id().equals("tls_1")) {
                throw new AssertionError("Wrong GET response.");
            }
            client.acknowledge("tls_1");
            rejects(client);
            rejects(client);
            try {
                client.acknowledge("tls_1");
                throw new AssertionError("Acknowledgement for the wrong order accepted.");
            } catch (IOException expected) {
                // A successful status alone cannot confirm an order.
            }
            rejects(client);
            rejects(new HttpDeliveryStore(endpoint, UUID.randomUUID().toString()));
            if (requests.get() != 6) {
                throw new AssertionError("The redirect was followed.");
            }
            var store = client.reconciliation();
            var grant = store.claim(operation);
            if (grant.state() != ReconciliationEngine.State.ACTIVE
                    || !grant.grant().equals(new DeliveryEngine.Grant(player, 1797700000))) {
                throw new AssertionError("Wrong authorization response.");
            }
            store.complete(operation, VipReconciliation.Result.RESTORED);
            System.out.println("PASS: HTTPS authenticated reconciliation claim and completion schema.");
            System.out.println("PASS: HTTPS GET, exact POST, HTTP 401/503, redirect, mismatched ACK and body limit.");
        } finally {
            server.stop(0);
        }
    }

    private static boolean validPost(HttpExchange exchange, String secret, String body) throws IOException {
        if (!("Bearer " + secret).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            reply(exchange, 401, "{}");
            return false;
        }
        var actual = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(),
                StandardCharsets.UTF_8));
        if (!exchange.getRequestMethod().equals("POST") || !JsonParser.parseString(body).equals(actual)) {
            reply(exchange, 400, "{}");
            return false;
        }
        return true;
    }

    private static void rejects(HttpDeliveryStore client) throws Exception {
        try {
            client.pending();
        } catch (IOException | java.util.concurrent.ExecutionException expected) {
            return;
        }
        throw new AssertionError("Invalid response accepted.");
    }

    private static void reply(HttpExchange exchange, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }
}
