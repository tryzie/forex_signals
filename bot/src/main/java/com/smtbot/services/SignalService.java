package com.smtbot.services;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.smtbot.config.AppConfig;
import com.smtbot.ctrader.CTraderClient;
import com.smtbot.ctrader.CTraderTrader;
import com.smtbot.db.TradeRepository;
import com.smtbot.models.Signal;
import com.smtbot.models.TradeResult;
import com.smtbot.utils.TransactionWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/** Webhook -> validate -> store -> Telegram -> (optional) cTrader execution. */
public final class SignalService implements CTraderClient.Listener {

    private static final Logger LOG = LoggerFactory.getLogger(SignalService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private final AppConfig cfg;
    private final TradeRepository repo;
    private final TelegramService telegram;
    private final CTraderTrader trader;    // null when CTRADER ENABLED="NO"
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "signal-executor");
        t.setDaemon(true);
        return t;
    });

    public SignalService(AppConfig cfg, TradeRepository repo, TelegramService telegram, CTraderTrader trader) {
        this.cfg = cfg;
        this.repo = repo;
        this.telegram = telegram;
        this.trader = trader;
    }

    /** Handles one TradingView webhook body. Returns quickly; execution runs in the background. */
    public TransactionWrapper<String> handleWebhook(String body, String remoteIp) {
        if (cfg.ipFilterEnabled && !cfg.allowedIps.contains(remoteIp)) {
            LOG.warn("Webhook from {} rejected: IP not in ALLOWED_IPS", remoteIp);
            return TransactionWrapper.error(403, "forbidden");
        }
        return handleSignal(body, remoteIp, cfg.maxSignalAgeSeconds, cfg.webhookSecret);
    }

    /** A signal found in a TradingView alert email. Email is slower than a webhook, so it has its own age limit. */
    public TransactionWrapper<String> handleEmail(AppConfig.Mailbox box, String body) {
        String secret = box.secret() != null ? box.secret() : cfg.webhookSecret;
        return handleSignal(body, "email:" + box.name(), cfg.emailMaxSignalAgeSeconds, secret);
    }

    private TransactionWrapper<String> handleSignal(String body, String remoteIp, long maxAgeSeconds, String expectedSecret) {
        JsonNode node;
        try {
            node = JSON.readTree(body);
        } catch (Exception e) {
            return TransactionWrapper.error(400, "body is not JSON (set the indicator's alert format to JSON)");
        }
        if (node == null || !node.isObject()) {
            return TransactionWrapper.error(400, "body is not a JSON object");
        }
        if (!constantTimeEquals(node.path("secret").asText(""), expectedSecret)) {
            LOG.warn("Webhook from {} rejected: wrong secret", remoteIp);
            return TransactionWrapper.error(401, "wrong secret");
        }

        Signal signal;
        try {
            ((com.fasterxml.jackson.databind.node.ObjectNode) node).remove("secret");
            signal = Signal.parse(node, node.toString());
        } catch (IllegalArgumentException e) {
            return TransactionWrapper.error(400, "invalid signal: " + e.getMessage());
        }

        long signalId;
        try {
            OptionalLong id = repo.insertSignal(signal);
            if (id.isEmpty()) {
                LOG.info("Duplicate signal ignored: {}", signal.signalKey());
                TransactionWrapper<String> w = new TransactionWrapper<>("duplicate");
                w.addMessage("duplicate signal ignored");
                return w;
            }
            signalId = id.getAsLong();
        } catch (Exception e) {
            LOG.error("Cannot store signal", e);
            telegram.broadcastAll("⚠️ <b>Database error</b> while storing a signal:\n" + TelegramService.esc(e.getMessage())
                    + "\n\n" + signalText(signal));
            return TransactionWrapper.error(500, "database error");
        }

        long ageSec = signal.sentAt() > 0 ? (System.currentTimeMillis() - signal.sentAt()) / 1000 : 0;
        boolean stale = ageSec > maxAgeSeconds;
        LOG.info("Signal #{} {} {} {} entry {} sl {} tp {}{}", signalId, signal.side(), signal.symbol(), signal.model(),
                signal.entry(), signal.stopLoss(), signal.takeProfit(), stale ? " (stale " + ageSec + "s)" : "");

        String execNote;
        if (stale) {
            execNote = "⏱ Not executed: alert is " + ageSec + "s old (limit " + maxAgeSeconds + "s)";
        } else if (trader == null) {
            execNote = "Signal only (auto-execution is off)";
        } else if (!cfg.allowedModels.contains(signal.model())) {
            execNote = "Signal only (" + signal.model() + " is not in EXECUTE_MODELS)";
        } else {
            execNote = "🤖 Placing order on cTrader " + cfg.ctraderEnvironment + "…";
        }
        telegram.broadcast(signal.model(), signalText(signal) + "\n\n<i>" + TelegramService.esc(execNote) + "</i>");

        boolean execute = !stale && trader != null && cfg.allowedModels.contains(signal.model());
        if (execute) {
            executor.submit(() -> execute(signalId, signal));
        } else {
            updateStatus(signalId, stale ? "SKIPPED" : "ALERTED", stale ? "stale alert (" + ageSec + "s)" : execNote);
        }
        TransactionWrapper<String> ok = new TransactionWrapper<>("accepted");
        ok.addMessage("signal #" + signalId + " accepted");
        return ok;
    }

    private void execute(long signalId, Signal signal) {
        TradeResult r;
        try {
            r = trader.execute(signal);
        } catch (RuntimeException e) {
            // submit() would swallow this and leave the signal RECEIVED with no Telegram follow-up.
            LOG.error("Execution of signal #{} crashed", signalId, e);
            r = TradeResult.failed("internal error: " + e);
        }
        String status = switch (r.status()) {
            case OPENED -> "EXECUTED";
            case SKIPPED -> "SKIPPED";
            case FAILED -> "FAILED";
        };
        updateStatus(signalId, status, r.reason());
        if (r.status() == TradeResult.Status.OPENED) {
            try {
                repo.insertTrade(signalId, cfg.ctraderEnvironment, cfg.ctraderAccountId, signal.side(), r);
            } catch (Exception e) {
                LOG.error("Trade opened but not stored", e);
            }
        }
        telegram.broadcast(signal.model(), resultText(signal, r));
    }

    private void updateStatus(long signalId, String status, String reason) {
        try {
            repo.updateSignalStatus(signalId, status, reason);
        } catch (Exception e) {
            LOG.error("Cannot update signal #{} status", signalId, e);
        }
    }

    // ---------------------------------------------------------------- cTrader events

    @Override
    public void onEvent(JsonNode msg) {
        if (msg.path("payloadType").asInt() != CTraderClient.EXECUTION_EVENT) {
            return;
        }
        // Same single thread as execute(): a close that arrives right after the fill is handled only after
        // insertTrade() stored the position, and DB work never blocks the cTrader socket reader.
        try {
            executor.execute(() -> recordClose(msg));
        } catch (RejectedExecutionException e) {
            LOG.warn("cTrader event dropped during shutdown");
        }
    }

    private void recordClose(JsonNode msg) {
        JsonNode p = msg.path("payload");
        if (p.path("ctidTraderAccountId").asLong() != cfg.ctraderAccountId) {
            return;
        }
        JsonNode detail = p.path("deal").path("closePositionDetail");
        JsonNode status = p.path("position").path("positionStatus");
        if (detail.isMissingNode() || !CTraderClient.isExecution(status, 2, "POSITION_STATUS_CLOSED")) {
            return;
        }
        long positionId = p.path("position").path("positionId").asLong();
        int md = detail.path("moneyDigits").asInt(p.path("deal").path("moneyDigits").asInt(2));
        double net = (detail.path("grossProfit").asLong() + detail.path("swap").asLong() + detail.path("commission").asLong())
                / Math.pow(10, md);
        Double closePrice = p.path("deal").has("executionPrice") ? p.path("deal").path("executionPrice").asDouble() : null;
        try {
            Map<String, Object> row = repo.closeTrade(positionId, closePrice, net);
            if (row == null) {
                return; // not a bot trade
            }
            int[] wl = repo.winLoss();
            String model = String.valueOf(row.get("model"));
            String html = (net > 0 ? "✅ <b>WIN</b>" : "❌ <b>LOSS</b>") + "  " + row.get("side") + " " + TelegramService.esc(cfg.ctraderSymbol)
                    + " closed\n"
                    + "Model: " + TelegramService.esc(cap(model)) + " sweep + " + TelegramService.esc(String.valueOf(row.get("entry_tf"))) + " CISD\n"
                    + "Entry " + plain(row.get("fill_price")) + " → Close " + (closePrice != null ? fmt(closePrice) : "-") + "\n"
                    + String.format(Locale.ROOT, "Net P/L: <b>%+.2f</b>", net) + "\n"
                    + "Bot record: " + wl[0] + "W / " + wl[1] + "L"
                    + (wl[0] + wl[1] > 0 ? String.format(Locale.ROOT, " (%.1f%%)", 100.0 * wl[0] / (wl[0] + wl[1])) : "");
            telegram.broadcast(model, html);
        } catch (Exception e) {
            LOG.error("Cannot record close of position {}", positionId, e);
        }
    }

    @Override
    public void onNotice(String text) {
        telegram.broadcastAll(TelegramService.esc(text));
    }

    @Override
    public void onConnectionChange(boolean connected, String reason) {
        telegram.broadcastAll(connected
                ? "🟢 cTrader " + cfg.ctraderEnvironment + " connected (account " + cfg.ctraderAccountId + ")"
                : "🔴 cTrader disconnected: " + TelegramService.esc(reason) + "\nThe bot keeps retrying. Signals still arrive but cannot be executed.");
    }

    /** Waits for an in-flight execution / close record before the DB pool is closed. */
    public void shutdown(long waitSeconds) {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(waitSeconds, TimeUnit.SECONDS)) {
                LOG.warn("Signal executor still busy after {}s; stopping it", waitSeconds);
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------------------------------------------------------------- messages

    static String signalText(Signal s) {
        String icon = s.side() == Signal.Side.BUY ? "🟢" : "🔴";
        String lots = s.pineLots() != null ? String.format(Locale.ROOT, "%.2f", s.pineLots()) : "-";
        return icon + " <b>" + s.side() + " " + TelegramService.esc(s.symbol()) + "</b>\n"
                + "Model: " + TelegramService.esc(cap(s.model())) + " SMT + " + TelegramService.esc(s.entryTf()) + " CISD\n"
                + (s.smt() == null || s.smt().isBlank() ? "" : "SMT: " + TelegramService.esc(s.smt()) + "\n")
                + "Entry: <code>" + fmt(s.entry()) + "</code>\n"
                + "SL: <code>" + fmt(s.stopLoss()) + "</code>\n"
                + "TP: <code>" + fmt(s.takeProfit()) + "</code>\n"
                + String.format(Locale.ROOT, "RR: 1:%.2f   Lots (indicator): %s", s.rr(), lots) + "\n"
                + "Candle: " + (s.barTime() > 0 ? TIME.format(Instant.ofEpochMilli(s.barTime())) : "-");
    }

    private String resultText(Signal s, TradeResult r) {
        return switch (r.status()) {
            case OPENED -> "✅ <b>Order filled</b> " + s.side() + " " + TelegramService.esc(s.symbol())
                    + " (" + cfg.ctraderEnvironment + ")\n"
                    + String.format(Locale.ROOT, "Lots: %.2f   Risk: %.2f (%.2f%% of %.2f)%n",
                    r.lots(), r.riskAmount(), cfg.riskPercent, r.balance())
                    + "Fill: <code>" + (r.fillPrice() != null ? fmt(r.fillPrice()) : "-") + "</code>\n"
                    + "SL: <code>" + fmt(r.stopLoss()) + "</code>   TP: <code>" + fmt(r.takeProfit()) + "</code>\n"
                    + "Position: " + r.positionId()
                    + (r.reason() != null ? "\n<i>" + TelegramService.esc(r.reason()) + "</i>" : "");
            case SKIPPED -> "⏭ <b>Not traded</b> " + s.side() + " " + TelegramService.esc(s.symbol()) + ": "
                    + TelegramService.esc(r.reason());
            case FAILED -> "⚠️ <b>Order failed</b> " + s.side() + " " + TelegramService.esc(s.symbol()) + ": "
                    + TelegramService.esc(r.reason());
        };
    }

    private static String fmt(double v) {
        return BigDecimal.valueOf(v).stripTrailingZeros().toPlainString();
    }

    private static String plain(Object v) {
        return v instanceof BigDecimal bd ? bd.stripTrailingZeros().toPlainString() : String.valueOf(v);
    }

    private static String cap(String s) {
        if (s.length() <= 1 || Character.isDigit(s.charAt(0))) {
            return s;
        }
        return s.charAt(0) + s.substring(1).toLowerCase(Locale.ROOT);
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
