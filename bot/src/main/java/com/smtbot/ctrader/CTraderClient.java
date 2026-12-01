package com.smtbot.ctrader;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.smtbot.config.AppConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * cTrader Open API connection using the JSON protocol over WebSocket (port 5036).
 * Handles application + account auth, heartbeats, request/response matching by
 * clientMsgId, and automatic reconnection.
 */
public final class CTraderClient implements WebSocket.Listener {

    private static final Logger LOG = LoggerFactory.getLogger(CTraderClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Payload types (OpenApiModelMessages.proto / OpenApiCommonMessages.proto). */
    public static final int ERROR_RES = 50;
    public static final int HEARTBEAT_EVENT = 51;
    public static final int APPLICATION_AUTH_REQ = 2100;
    public static final int ACCOUNT_AUTH_REQ = 2102;
    public static final int NEW_ORDER_REQ = 2106;
    public static final int AMEND_POSITION_SLTP_REQ = 2110;
    public static final int SYMBOLS_LIST_REQ = 2114;
    public static final int SYMBOL_BY_ID_REQ = 2116;
    public static final int TRADER_REQ = 2121;
    public static final int RECONCILE_REQ = 2124;
    public static final int EXECUTION_EVENT = 2126;
    public static final int ORDER_ERROR_EVENT = 2132;
    public static final int OA_ERROR_RES = 2142;
    public static final int REFRESH_TOKEN_REQ = 2173;
    public static final int ACCOUNTS_TOKEN_INVALIDATED_EVENT = 2147;
    public static final int CLIENT_DISCONNECT_EVENT = 2148;
    public static final int ACCOUNT_DISCONNECT_EVENT = 2164;

    public interface Listener {
        void onEvent(JsonNode message);

        void onConnectionChange(boolean connected, String reason);

        /** Something the user should know about (e.g. token refreshed, or refresh failed). */
        default void onNotice(String text) {
        }
    }

    public static final class CTraderException extends Exception {
        private final String errorCode;

        public CTraderException(String errorCode, String description) {
            super(errorCode + (description == null || description.isBlank() ? "" : ": " + description));
            this.errorCode = errorCode;
        }

        public String errorCode() {
            return errorCode;
        }
    }

    /** orderIds: orders created by this request, so follow-up events lacking our clientMsgId still match. */
    private record Pending(CompletableFuture<JsonNode> future, Predicate<JsonNode> done, Set<Long> orderIds) {
    }

    private final AppConfig cfg;
    private final URI uri;
    private final HttpClient http;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1, r -> {
        Thread t = new Thread(r, "ctrader-scheduler");
        t.setDaemon(true);
        return t;
    });
    private final StringBuilder inbound = new StringBuilder();
    private final Object sendLock = new Object();

    private volatile Listener listener;
    private volatile WebSocket ws;
    private volatile boolean ready;
    private volatile boolean stopping;
    private volatile boolean reconnectScheduled;
    private volatile boolean tokenInvalidated;
    private volatile String lastDisconnectReason = "not connected yet";
    private int reconnectDelaySec = 5;

    public CTraderClient(AppConfig cfg) {
        this.cfg = cfg;
        String host = cfg.ctraderEnvironment.equals("LIVE") ? "live.ctraderapi.com" : "demo.ctraderapi.com";
        this.uri = URI.create(cfg.ctraderHostOverride != null && !cfg.ctraderHostOverride.isBlank()
                ? cfg.ctraderHostOverride : "wss://" + host + ":5036");
        this.http = HttpClient.newBuilder()
                .proxy(ProxySelector.getDefault())
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public boolean isReady() {
        return ready;
    }

    public String lastDisconnectReason() {
        return lastDisconnectReason;
    }

    public void start() {
        scheduler.scheduleAtFixedRate(this::heartbeat, 10, 10, TimeUnit.SECONDS);
        scheduler.execute(this::connect);
    }

    public void stop() {
        stopping = true;
        ready = false;
        WebSocket s = ws;
        if (s != null) {
            s.sendClose(WebSocket.NORMAL_CLOSURE, "shutdown");
        }
        scheduler.shutdownNow();
    }

    private void connect() {
        if (stopping) {
            return;
        }
        reconnectScheduled = false;
        try {
            LOG.info("cTrader: connecting to {} ({})", uri, cfg.ctraderEnvironment);
            ws = http.newWebSocketBuilder().buildAsync(uri, this).get(20, TimeUnit.SECONDS);

            ObjectNode app = JSON.createObjectNode();
            app.put("clientId", cfg.ctraderClientId);
            app.put("clientSecret", cfg.ctraderClientSecret);
            request(APPLICATION_AUTH_REQ, app, 15);

            if (tokenInvalidated) {
                refreshTokens();
            }
            try {
                accountAuth();
            } catch (CTraderException e) {
                if (cfg.ctraderRefreshToken == null || cfg.ctraderRefreshToken.isBlank()) {
                    throw e;
                }
                LOG.warn("cTrader: account auth failed ({}), refreshing the access token", e.getMessage());
                refreshTokens();
                accountAuth();
            }

            ready = true;
            reconnectDelaySec = 5;
            LOG.info("cTrader: authorised for account {}", cfg.ctraderAccountId);
            Listener l = listener;
            if (l != null) {
                l.onConnectionChange(true, "authorised");
            }
        } catch (Exception e) {
            String reason = rootMessage(e);
            LOG.error("cTrader: connect/auth failed: {}", reason);
            lastDisconnectReason = reason;
            WebSocket s = ws;
            if (s != null) {
                s.abort();
            }
            handleDisconnect(reason);
        }
    }

    private void accountAuth() throws Exception {
        ObjectNode acc = JSON.createObjectNode();
        acc.put("ctidTraderAccountId", cfg.ctraderAccountId);
        acc.put("accessToken", cfg.ctraderAccessToken);
        request(ACCOUNT_AUTH_REQ, acc, 15);
    }

    /**
     * Exchanges the refresh token for a new access + refresh token (the old refresh token stops working),
     * then saves both, encrypted, into conf.xml so a restart uses the new ones.
     */
    private void refreshTokens() throws Exception {
        if (cfg.ctraderRefreshToken == null || cfg.ctraderRefreshToken.isBlank()) {
            throw new CTraderException("NO_REFRESH_TOKEN", "access token rejected and no REFRESH_TOKEN in conf.xml");
        }
        ObjectNode req = JSON.createObjectNode();
        req.put("refreshToken", cfg.ctraderRefreshToken);
        JsonNode res = request(REFRESH_TOKEN_REQ, req, 15).path("payload");
        String access = res.path("accessToken").asText("");
        String refresh = res.path("refreshToken").asText("");
        if (access.isBlank()) {
            throw new CTraderException("REFRESH_FAILED", "no accessToken in refresh response");
        }
        cfg.ctraderAccessToken = access;
        if (!refresh.isBlank()) {
            cfg.ctraderRefreshToken = refresh;
        }
        tokenInvalidated = false;
        Listener l = listener;
        try {
            java.util.Map<String, String> values = new java.util.LinkedHashMap<>();
            values.put("/API/CTRADER/ACCESS_TOKEN", cfg.ctraderAccessToken);
            values.put("/API/CTRADER/REFRESH_TOKEN", cfg.ctraderRefreshToken);
            com.smtbot.config.ConfXMLHandler.updateEncrypted(cfg.confPath, values);
            LOG.info("cTrader: access token refreshed and saved to conf.xml (expires in {}s)", res.path("expiresIn").asLong());
            if (l != null) {
                l.onNotice("🔑 cTrader access token refreshed and saved to conf.xml");
            }
        } catch (Exception e) {
            LOG.error("cTrader: token refreshed but conf.xml could NOT be updated: {}", e.toString());
            if (l != null) {
                l.onNotice("⚠️ cTrader token refreshed but conf.xml could not be saved (" + e.getMessage()
                        + "). The bot works until restart; then paste new tokens from the cTrader Playground.");
            }
        }
    }

    private void handleDisconnect(String reason) {
        boolean wasReady = ready;
        ready = false;
        lastDisconnectReason = reason;
        pending.values().forEach(p -> p.future().completeExceptionally(new CTraderException("DISCONNECTED", reason)));
        pending.clear();
        Listener l = listener;
        if (l != null && wasReady) {
            l.onConnectionChange(false, reason);
        }
        scheduleReconnect();
    }

    private synchronized void scheduleReconnect() {
        if (stopping || reconnectScheduled) {
            return;
        }
        reconnectScheduled = true;
        int delay = reconnectDelaySec;
        reconnectDelaySec = Math.min(reconnectDelaySec * 2, 300);
        LOG.info("cTrader: reconnecting in {}s", delay);
        scheduler.schedule(this::connect, delay, TimeUnit.SECONDS);
    }

    private void heartbeat() {
        WebSocket s = ws;
        if (s == null || s.isOutputClosed()) {
            return;
        }
        ObjectNode hb = JSON.createObjectNode();
        hb.put("payloadType", HEARTBEAT_EVENT);
        hb.set("payload", JSON.createObjectNode());
        try {
            sendRaw(hb.toString());
        } catch (Exception e) {
            LOG.debug("heartbeat failed: {}", e.toString());
        }
    }

    /** Sends a request and waits for the first response with the same clientMsgId. */
    public JsonNode request(int payloadType, ObjectNode payload, int timeoutSec) throws Exception {
        return requestUntil(payloadType, payload, m -> true, timeoutSec);
    }

    /**
     * Sends a request and waits until a response with the same clientMsgId matches {@code done}
     * (e.g. ORDER_FILLED after ORDER_ACCEPTED). Error responses fail immediately.
     */
    public JsonNode requestUntil(int payloadType, ObjectNode payload, Predicate<JsonNode> done, int timeoutSec)
            throws Exception {
        WebSocket s = ws;
        if (s == null || s.isOutputClosed()) {
            throw new CTraderException("DISCONNECTED", lastDisconnectReason);
        }
        String id = "smt-" + UUID.randomUUID();
        Pending p = new Pending(new CompletableFuture<>(), done, ConcurrentHashMap.newKeySet());
        pending.put(id, p);
        ObjectNode msg = JSON.createObjectNode();
        msg.put("clientMsgId", id);
        msg.put("payloadType", payloadType);
        msg.set("payload", payload);
        try {
            sendRaw(msg.toString());
            return p.future().get(timeoutSec, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            throw e.getCause() instanceof Exception ex ? ex : e;
        } catch (java.util.concurrent.TimeoutException e) {
            throw new CTraderException("TIMEOUT", "no response to payloadType " + payloadType + " within " + timeoutSec + "s");
        } finally {
            pending.remove(id);
        }
    }

    private void sendRaw(String text) throws Exception {
        synchronized (sendLock) {
            WebSocket s = ws;
            if (s == null) {
                throw new CTraderException("DISCONNECTED", lastDisconnectReason);
            }
            s.sendText(text, true).get(10, TimeUnit.SECONDS);
        }
    }

    // ---------------------------------------------------------------- WebSocket.Listener

    @Override
    public void onOpen(WebSocket webSocket) {
        webSocket.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
        inbound.append(data);
        if (last) {
            String text = inbound.toString();
            inbound.setLength(0);
            try {
                dispatch(JSON.readTree(text));
            } catch (Exception e) {
                LOG.warn("cTrader: cannot handle a {}-char message ({})", text.length(), e.toString());
            }
        }
        webSocket.request(1);
        return null;
    }

    private void dispatch(JsonNode msg) {
        int type = msg.path("payloadType").asInt();
        if (type == HEARTBEAT_EVENT) {
            return;
        }
        JsonNode payload = msg.path("payload");
        String id = msg.path("clientMsgId").asText(null);
        Pending p = id != null ? pending.get(id) : null;
        if (p == null && (type == EXECUTION_EVENT || type == ORDER_ERROR_EVENT)) {
            // Not guaranteed by the docs that every follow-up event (e.g. ORDER_FILLED after ORDER_ACCEPTED)
            // echoes clientMsgId, so also match on an orderId we already saw for a pending request.
            long orderId = payload.path("order").path("orderId").asLong(payload.path("orderId").asLong(-1));
            if (orderId > 0) {
                p = pending.values().stream().filter(x -> x.orderIds().contains(orderId)).findFirst().orElse(null);
            }
        }
        if (p != null) {
            if (payload.path("order").has("orderId")) {
                p.orderIds().add(payload.path("order").path("orderId").asLong());
            }
            if (type == OA_ERROR_RES || type == ERROR_RES || type == ORDER_ERROR_EVENT) {
                p.future().completeExceptionally(new CTraderException(
                        payload.path("errorCode").asText("ERROR"), payload.path("description").asText("")));
            } else if (isExecution(payload.path("executionType"), 7, "ORDER_REJECTED")) {
                p.future().completeExceptionally(new CTraderException("ORDER_REJECTED",
                        payload.path("errorCode").asText("")));
            } else if (p.done().test(msg)) {
                p.future().complete(msg);
            }
            return;
        }
        if (type == ACCOUNTS_TOKEN_INVALIDATED_EVENT || type == CLIENT_DISCONNECT_EVENT || type == ACCOUNT_DISCONNECT_EVENT) {
            if (type == ACCOUNTS_TOKEN_INVALIDATED_EVENT) {
                tokenInvalidated = true;
            }
            String reason = "server event " + type + " " + payload.path("reason").asText("");
            LOG.warn("cTrader: {}", reason);
            WebSocket s = ws;
            if (s != null) {
                s.abort();
            }
            handleDisconnect(reason.trim());
            return;
        }
        Listener l = listener;
        if (l != null) {
            try {
                l.onEvent(msg);
            } catch (Exception e) {
                LOG.warn("cTrader: event handler failed: {}", e.toString());
            }
        }
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
        if (webSocket == ws && !stopping) {
            LOG.warn("cTrader: socket closed {} {}", statusCode, reason);
            handleDisconnect("socket closed " + statusCode + " " + reason);
        }
        return null;
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
        if (webSocket == ws && !stopping) {
            LOG.warn("cTrader: socket error {}", error.toString());
            handleDisconnect("socket error: " + error.getMessage());
        }
    }

    // ---------------------------------------------------------------- helpers

    /** Enums may arrive as numbers or names depending on the server; accept both. */
    public static boolean isExecution(JsonNode v, int number, String name) {
        if (v == null || v.isMissingNode() || v.isNull()) {
            return false;
        }
        return v.isNumber() ? v.asInt() == number : name.equalsIgnoreCase(v.asText());
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && !(t instanceof CTraderException)) {
            t = t.getCause();
        }
        return t.getMessage() != null ? t.getMessage() : t.toString();
    }
}
