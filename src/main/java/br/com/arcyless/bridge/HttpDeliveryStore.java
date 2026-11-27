package br.com.arcyless.bridge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

final class HttpDeliveryStore implements DeliveryEngine.Store {
    static final String STAGING_PATH = "/api/staging/delivery";
    private static final String VERSION = "1";
    private static final int MAX_BODY = 64 * 1024;
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final URI endpoint;
    private final String token;

    HttpDeliveryStore(URI endpoint, String token) {
        if (!"https".equalsIgnoreCase(endpoint.getScheme()) || endpoint.getHost() == null
                || endpoint.getUserInfo() != null || endpoint.getQuery() != null
                || endpoint.getFragment() != null
                || !("/api/delivery".equals(endpoint.getRawPath()) || isStaging(endpoint)
                    || "/api/v2/delivery".equals(endpoint.getRawPath())
                    || "/api/v2/identities".equals(endpoint.getRawPath()))) {
            throw new IllegalArgumentException("Invalid HTTPS delivery endpoint.");
        }
        if (token == null || !token.matches("[A-Za-z0-9._~+/=-]{32,512}")) {
            throw new IllegalArgumentException("Missing or invalid bearer token.");
        }
        this.endpoint = endpoint;
        this.token = token;
    }

    static boolean isStaging(URI endpoint) {
        return STAGING_PATH.equals(endpoint.getRawPath());
    }

    @Override
    public List<DeliveryEngine.Order> pending() throws Exception {
        return parsePending(exchange(request().GET().build()));
    }

    @Override
    public void acknowledge(String id) throws Exception {
        String payload = JSON.toJson(Map.of("contractVersion", VERSION, "id", id));
        JsonObject reply = envelope(exchange(request().header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload)).build()));
        if (!id.equals(string(reply, "id")) || !"delivered".equals(string(reply, "status"))) {
            throw new IOException("Invalid delivery acknowledgement.");
        }
    }

    private HttpRequest.Builder request() {
        return request(endpoint);
    }

    private HttpRequest.Builder request(URI target) {
        return HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(12))
                .header("Authorization", "Bearer " + token).header("Accept", "application/json");
    }

    PaidDeliveryV2.Store paidDelivery() {
        if (!"/api/v2/delivery".equals(endpoint.getRawPath())) {
            throw new IllegalArgumentException("Invalid v2 delivery path.");
        }
        return new PaidDeliveryV2.Store() {
            @Override
            public PaidDeliveryV2.Claim claim() throws Exception {
                return parsePaidClaim(postV2(Map.of("contractVersion", "2", "action", "claim")));
            }

            @Override
            public boolean acknowledge(PaidDeliveryV2.Claim claim) throws Exception {
                var response = postV2(Map.of("contractVersion", "2", "action", "ack",
                        "orderId", claim.plan().orderId().toString(), "leaseId", claim.leaseId().toString()));
                return switch (string(response, "status")) {
                    case "delivered" -> true;
                    case "conflict", "not_found" -> false;
                    default -> throw new IOException("Invalid v2 ACK.");
                };
            }
        };
    }

    private JsonObject postV2(Map<String, String> fields) throws Exception {
        return object(exchange(request().header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.toJson(fields))).build()));
    }

    JsonObject registerJavaIdentity(UUID uuid, String nickname) throws Exception {
        if (!"/api/v2/identities".equals(endpoint.getRawPath())) {
            throw new IllegalArgumentException("Invalid identity path.");
        }
        var payload = Map.of("contractVersion", "2", "playerUuid", uuid.toString(),
                "nickname", nickname, "platform", "java_offline", "authenticated", true);
        return object(exchange(request().header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.toJson(payload))).build()));
    }

    static PaidDeliveryV2.Claim parsePaidClaim(JsonObject reply) throws IOException {
        if (!"2".equals(string(reply, "contractVersion"))) {
            throw new IOException("Unsupported delivery contract.");
        }
        return switch (string(reply, "status")) {
            case "idle" -> null;
            case "claimed" -> {
                var value = reply.get("expiresAt");
                if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
                        || !value.getAsString().matches("0|[1-9][0-9]{0,11}")) {
                    throw new IOException("Invalid v2 grant expiry.");
                }
                yield new PaidDeliveryV2.Claim(
                        new PaidDeliveryV2.Plan(parseUuid(string(reply, "orderId")),
                                parseUuid(string(reply, "playerUuid")),
                                string(reply, "product"), value.getAsLong()),
                        parseUuid(string(reply, "leaseId")));
            }
            default -> throw new IOException("Invalid v2 claim status.");
        };
    }

    ReconciliationEngine.Store reconciliation() {
        return new ReconciliationEngine.Store() {
            @Override
            public ReconciliationEngine.Decision claim(UUID operationId) throws Exception {
                var reply = reconcilePost("claim", operationId, Map.of());
                return parseDecision(reply);
            }

            @Override
            public void complete(UUID operationId, VipReconciliation.Result outcome) throws Exception {
                var reply = reconcilePost("complete", operationId,
                        Map.of("outcome", outcome.name().toLowerCase(java.util.Locale.ROOT)));
                if (!"completed".equals(string(reply, "status"))) {
                    throw new IOException("Invalid reconciliation completion.");
                }
            }
        };
    }

    private JsonObject reconcilePost(String action, UUID operationId, Map<String, String> extra) throws Exception {
        var body = new java.util.HashMap<>(extra);
        body.put("contractVersion", VERSION);
        body.put("operationId", operationId.toString());
        String path = endpoint.getRawPath().replaceFirst("/delivery$", "/reconciliation/" + action);
        JsonObject response = envelope(exchange(request(endpoint.resolve(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.toJson(body))).build()));
        if (!operationId.toString().equals(string(response, "operationId"))) {
            throw new IOException("Mismatched reconciliation operation.");
        }
        return response;
    }

    static ReconciliationEngine.Decision parseDecision(JsonObject reply) throws IOException {
        return switch (string(reply, "status")) {
            case "active" -> {
                UUID player = parseUuid(string(reply, "playerUuid"));
                var expiry = reply.get("expiresAt");
                if (expiry == null || !expiry.isJsonPrimitive() || !expiry.getAsJsonPrimitive().isNumber()
                        || !expiry.getAsString().matches("0|[1-9][0-9]{0,11}")) {
                    throw new IOException("Invalid reconciliation expiry.");
                }
                yield new ReconciliationEngine.Decision(ReconciliationEngine.State.ACTIVE,
                        new DeliveryEngine.Grant(player, expiry.getAsLong()));
            }
            case "inactive" -> {
                parseUuid(string(reply, "playerUuid"));
                if (!List.of("revoked", "cancelled", "expired").contains(string(reply, "reason"))) {
                    throw new IOException("Invalid inactive status.");
                }
                yield new ReconciliationEngine.Decision(ReconciliationEngine.State.INACTIVE, null);
            }
            case "idle" -> new ReconciliationEngine.Decision(ReconciliationEngine.State.IDLE, null);
            case "completed" -> new ReconciliationEngine.Decision(ReconciliationEngine.State.COMPLETED, null);
            default -> throw new IOException("Invalid reconciliation status.");
        };
    }

    private static UUID parseUuid(String value) throws IOException {
        UUID result;
        try {
            result = UUID.fromString(value);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid delivery UUID.");
        }
        if (!result.toString().equals(value)) {
            throw new IOException("Non-canonical delivery UUID.");
        }
        return result;
    }

    private String exchange(HttpRequest request) throws Exception {
        var operation = client.sendAsync(request, response -> new LimitedBody());
        try {
            var response = operation.get(15, TimeUnit.SECONDS);
            if (response.statusCode() != 200) {
                throw new IOException("Delivery endpoint returned HTTP " + response.statusCode() + ".");
            }
            return new String(response.body(), StandardCharsets.UTF_8);
        } finally {
            if (!operation.isDone()) {
                operation.cancel(true);
            }
        }
    }

    static List<DeliveryEngine.Order> parsePending(String text) throws IOException {
        var payload = envelope(text);
        var orders = payload.get("orders");
        if (orders == null || !orders.isJsonArray() || orders.getAsJsonArray().size() > 50) {
            throw new IOException("Invalid delivery batch.");
        }
        var found = new ArrayList<DeliveryEngine.Order>();
        for (var value : orders.getAsJsonArray()) {
            var order = value.getAsJsonObject();
            found.add(new DeliveryEngine.Order(string(order, "id"), string(order, "product"),
                    string(order, "minecraftUsername")));
        }
        return List.copyOf(found);
    }

    private static JsonObject envelope(String text) throws IOException {
        var parsed = object(text);
        if (!VERSION.equals(string(parsed, "contractVersion"))) {
            throw new IOException("Unsupported delivery contract.");
        }
        return parsed;
    }

    private static JsonObject object(String text) throws IOException {
        JsonElement parsed = JSON.fromJson(text, JsonElement.class);
        if (parsed == null || !parsed.isJsonObject()) {
            throw new IOException("Invalid delivery response.");
        }
        return parsed.getAsJsonObject();
    }

    private static String string(JsonObject object, String key) throws IOException {
        var field = object.get(key);
        if (field == null || !field.isJsonPrimitive() || !field.getAsJsonPrimitive().isString()) {
            throw new IOException("Invalid delivery field.");
        }
        return field.getAsString();
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override
        public CompletableFuture<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > MAX_BODY - bytes.size()) {
                    subscription.cancel();
                    result.completeExceptionally(new IOException("Delivery body exceeded its limit."));
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable failure) {
            result.completeExceptionally(failure);
        }

        @Override
        public void onComplete() {
            result.complete(bytes.toByteArray());
        }
    }
}
