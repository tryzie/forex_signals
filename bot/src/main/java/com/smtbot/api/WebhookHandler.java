package com.smtbot.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.smtbot.config.AppConfig;
import com.smtbot.services.SignalService;
import com.smtbot.utils.TransactionWrapper;
import io.undertow.server.HttpHandler;
import io.undertow.server.RequestTooBigException;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** POST {base}/webhook/tradingview  — body is the indicator's JSON alert. Wrap in a BlockingHandler. */
public final class WebhookHandler implements HttpHandler {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_BODY = 16 * 1024;

    private final AppConfig cfg;
    private final SignalService service;

    public WebhookHandler(AppConfig cfg, SignalService service) {
        this.cfg = cfg;
        this.service = service;
    }

    @Override
    public void handleRequest(HttpServerExchange exchange) throws Exception {
        String body;
        if (exchange.getRequestContentLength() > MAX_BODY) {
            reply(exchange, TransactionWrapper.error(413, "body too large"));
            exchange.setPersistent(false);
            return;
        }
        // Undertow aborts the read (and the connection) past this size, so a huge chunked body is never drained.
        exchange.setMaxEntitySize(MAX_BODY + 1);
        try (InputStream in = exchange.getInputStream()) {
            byte[] bytes = in.readNBytes(MAX_BODY + 1);
            if (bytes.length > MAX_BODY) {
                exchange.setPersistent(false);
                reply(exchange, TransactionWrapper.error(413, "body too large"));
                return;
            }
            body = new String(bytes, StandardCharsets.UTF_8);
        } catch (RequestTooBigException e) {
            exchange.setPersistent(false);
            reply(exchange, TransactionWrapper.error(413, "body too large"));
            return;
        }
        reply(exchange, service.handleWebhook(body, clientIp(exchange)));
    }

    private String clientIp(HttpServerExchange exchange) {
        if (cfg.trustProxyHeader) {
            // The proxy APPENDS the peer it saw; earlier entries are whatever the client sent and can be forged.
            String fwd = exchange.getRequestHeaders().getLast("X-Forwarded-For");
            if (fwd != null && !fwd.isBlank()) {
                String[] hops = fwd.split(",");
                return hops[hops.length - 1].trim();
            }
            String real = exchange.getRequestHeaders().getFirst("X-Real-IP");
            if (real != null && !real.isBlank()) {
                return real.trim();
            }
        }
        return exchange.getSourceAddress().getAddress().getHostAddress();
    }

    static void reply(HttpServerExchange exchange, TransactionWrapper<?> w) {
        ObjectNode out = JSON.createObjectNode();
        out.put("ok", !w.hasErrors());
        if (w.hasErrors()) {
            out.put("error", w.getErrors());
        } else {
            out.put("result", String.valueOf(w.getData()));
            if (!w.getMessages().isEmpty()) {
                out.put("message", String.join("; ", w.getMessages()));
            }
        }
        exchange.setStatusCode(w.hasErrors() ? w.getStatusCode() : 200);
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "application/json");
        exchange.getResponseSender().send(out.toString());
    }
}
