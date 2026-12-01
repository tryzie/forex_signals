package com.smtbot.ctrader;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.smtbot.config.AppConfig;
import com.smtbot.models.Signal;
import com.smtbot.models.TradeResult;
import com.smtbot.services.RiskCalculator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;

/**
 * Turns a signal into a market order:
 *   symbol lookup -> open-trade limit -> balance -> 1% sizing -> market order with relative SL/TP
 *   -> once filled, move SL/TP to the exact structural levels from the alert.
 */
public final class CTraderTrader {

    private static final Logger LOG = LoggerFactory.getLogger(CTraderTrader.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Cached symbol specification. Volumes are in cTrader protocol units (1/100 of a unit). */
    public record SymbolInfo(long id, String name, int digits, int pipPosition,
                             long minVolume, long maxVolume, long stepVolume, long lotSize) {
        double pip() {
            return Math.pow(10, -pipPosition);
        }
    }

    private final AppConfig cfg;
    private final CTraderClient client;
    private volatile SymbolInfo symbol;

    public CTraderTrader(AppConfig cfg, CTraderClient client) {
        this.cfg = cfg;
        this.client = client;
    }

    public synchronized TradeResult execute(Signal s) {
        if (!cfg.allowedModels.contains(s.model())) {
            return TradeResult.skipped("model " + s.model() + " is not in EXECUTE_MODELS");
        }
        if (!client.isReady()) {
            return TradeResult.failed("cTrader not connected (" + client.lastDisconnectReason() + ")");
        }
        try {
            SymbolInfo sym = symbol();
            if (!normalise(s.symbol()).equals(normalise(sym.name()))) {
                return TradeResult.skipped("alert symbol " + s.symbol() + " does not match conf SYMBOL " + sym.name());
            }

            int open = openBotPositions();
            if (open >= cfg.maxOpenTrades) {
                return TradeResult.skipped(open + " bot trade(s) already open (MAX_OPEN_TRADES=" + cfg.maxOpenTrades + ")");
            }

            double balance = balance();
            double slDist = RiskCalculator.roundPrice(s.riskDistance(), sym.digits());
            double tpDist = RiskCalculator.roundPrice(Math.abs(s.takeProfit() - s.entry()), sym.digits());
            long volume = RiskCalculator.volume(balance, cfg.riskPercent, cfg.accountCcyPerUsd, slDist,
                    sym.minVolume(), sym.maxVolume(), sym.stepVolume());
            if (volume == 0) {
                return TradeResult.skipped(String.format(Locale.ROOT,
                        "%.2f%% of %.2f is too small for the minimum volume with a %.1f pip stop",
                        cfg.riskPercent, balance, slDist / sym.pip()));
            }
            double lots = (double) volume / sym.lotSize();
            double risk = RiskCalculator.riskAmount(volume, slDist, cfg.accountCcyPerUsd);

            ObjectNode order = JSON.createObjectNode();
            order.put("ctidTraderAccountId", cfg.ctraderAccountId);
            order.put("symbolId", sym.id());
            order.put("orderType", 1);                                  // MARKET
            order.put("tradeSide", s.side() == Signal.Side.BUY ? 1 : 2); // BUY = 1, SELL = 2
            order.put("volume", volume);
            order.put("relativeStopLoss", RiskCalculator.relative(slDist, sym.digits()));
            order.put("relativeTakeProfit", RiskCalculator.relative(tpDist, sym.digits()));
            order.put("label", cfg.ctraderLabel);
            order.put("comment", s.model() + " sweep " + s.entryTf() + " CISD");

            LOG.info("cTrader: sending {} {} volume {} ({} lots) risk {}", s.side(), sym.name(), volume,
                    String.format(Locale.ROOT, "%.2f", lots), String.format(Locale.ROOT, "%.2f", risk));
            JsonNode filled = client.requestUntil(CTraderClient.NEW_ORDER_REQ, order,
                    m -> m.path("payloadType").asInt() == CTraderClient.EXECUTION_EVENT
                            && (isFilled(m) || isCancelled(m)),
                    30);
            JsonNode pos = filled.path("payload").path("position");
            boolean partOpen = CTraderClient.isExecution(pos.path("positionStatus"), 1, "POSITION_STATUS_OPEN")
                    && pos.path("tradeData").path("volume").asLong() > 0;
            if (!isFilled(filled) && partOpen) {
                // IOC market order partially filled, remainder cancelled: a smaller position is open.
                volume = pos.path("tradeData").path("volume").asLong();
                lots = (double) volume / sym.lotSize();
                risk = RiskCalculator.riskAmount(volume, slDist, cfg.accountCcyPerUsd);
                LOG.warn("cTrader: order only partially filled, open volume {}", volume);
            } else if (!isFilled(filled)) {
                // A MARKET order can be cancelled/expired instead of filled (no liquidity, market closed).
                return TradeResult.failed("order not filled: " + filled.path("payload").path("executionType").asText()
                        + " " + filled.path("payload").path("errorCode").asText(""));
            }

            JsonNode p = filled.path("payload");
            long positionId = p.path("position").path("positionId").asLong();
            Long orderId = p.path("order").has("orderId") ? p.path("order").path("orderId").asLong() : null;
            Double fill = p.path("deal").has("executionPrice") ? p.path("deal").path("executionPrice").asDouble()
                    : p.path("position").has("price") ? p.path("position").path("price").asDouble() : null;

            // Move the protective levels to the exact sweep / HTF levels if the fill is close to the alert price.
            double sl = s.stopLoss();
            double tp = s.takeProfit();
            boolean amended = false;
            String note = null;
            if (fill != null) {
                double driftPips = Math.abs(fill - s.entry()) / sym.pip();
                boolean levelsValid = s.side() == Signal.Side.BUY ? (sl < fill && fill < tp) : (tp < fill && fill < sl);
                if (driftPips <= cfg.maxEntryDriftPips && levelsValid) {
                    try {
                        ObjectNode amend = JSON.createObjectNode();
                        amend.put("ctidTraderAccountId", cfg.ctraderAccountId);
                        amend.put("positionId", positionId);
                        amend.put("stopLoss", RiskCalculator.roundPrice(sl, sym.digits()));
                        amend.put("takeProfit", RiskCalculator.roundPrice(tp, sym.digits()));
                        client.request(CTraderClient.AMEND_POSITION_SLTP_REQ, amend, 15);
                        amended = true;
                    } catch (Exception e) {
                        note = "could not move SL/TP to the alert levels (" + e.getMessage() + "), kept same-distance SL/TP";
                    }
                } else {
                    note = String.format(Locale.ROOT, "fill drifted %.1f pips from the alert, kept same-distance SL/TP", driftPips);
                }
                if (!amended) {
                    sl = s.side() == Signal.Side.BUY ? fill - slDist : fill + slDist;
                    tp = s.side() == Signal.Side.BUY ? fill + tpDist : fill - tpDist;
                }
            }
            return new TradeResult(TradeResult.Status.OPENED, note, positionId, orderId, volume, lots, fill,
                    RiskCalculator.roundPrice(sl, sym.digits()), RiskCalculator.roundPrice(tp, sym.digits()),
                    risk, balance, amended);
        } catch (CTraderClient.CTraderException e) {
            return TradeResult.failed(e.getMessage());
        } catch (Exception e) {
            LOG.error("cTrader: execution failed", e);
            return TradeResult.failed(e.toString());
        }
    }

    private SymbolInfo symbol() throws Exception {
        SymbolInfo cached = symbol;
        if (cached != null) {
            return cached;
        }
        ObjectNode req = JSON.createObjectNode();
        req.put("ctidTraderAccountId", cfg.ctraderAccountId);
        JsonNode list = client.request(CTraderClient.SYMBOLS_LIST_REQ, req, 30).path("payload").path("symbol");
        String wanted = normalise(cfg.ctraderSymbol);
        long id = -1;
        String name = null;
        for (JsonNode s : list) {
            if (normalise(s.path("symbolName").asText()).equals(wanted)) {
                id = s.path("symbolId").asLong();
                name = s.path("symbolName").asText();
                break;
            }
        }
        if (id < 0) {
            throw new CTraderClient.CTraderException("SYMBOL_NOT_FOUND", cfg.ctraderSymbol + " is not on this account");
        }
        ObjectNode byId = JSON.createObjectNode();
        byId.put("ctidTraderAccountId", cfg.ctraderAccountId);
        byId.putArray("symbolId").add(id);
        JsonNode d = client.request(CTraderClient.SYMBOL_BY_ID_REQ, byId, 30).path("payload").path("symbol").path(0);
        SymbolInfo info = new SymbolInfo(id, name,
                d.path("digits").asInt(5),
                d.path("pipPosition").asInt(4),
                d.path("minVolume").asLong(100_000),
                d.path("maxVolume").asLong(0),
                d.path("stepVolume").asLong(100_000),
                d.path("lotSize").asLong(10_000_000));
        LOG.info("cTrader: symbol {}", info);
        symbol = info;
        return info;
    }

    private int openBotPositions() throws Exception {
        ObjectNode req = JSON.createObjectNode();
        req.put("ctidTraderAccountId", cfg.ctraderAccountId);
        JsonNode positions = client.request(CTraderClient.RECONCILE_REQ, req, 20).path("payload").path("position");
        int n = 0;
        for (JsonNode pos : positions) {
            if (cfg.ctraderLabel.equals(pos.path("tradeData").path("label").asText())) {
                n++;
            }
        }
        return n;
    }

    private double balance() throws Exception {
        ObjectNode req = JSON.createObjectNode();
        req.put("ctidTraderAccountId", cfg.ctraderAccountId);
        JsonNode trader = client.request(CTraderClient.TRADER_REQ, req, 20).path("payload").path("trader");
        int digits = trader.path("moneyDigits").asInt(2);
        return trader.path("balance").asLong() / Math.pow(10, digits);
    }

    private static boolean isFilled(JsonNode m) {
        return CTraderClient.isExecution(m.path("payload").path("executionType"), 3, "ORDER_FILLED");
    }

    private static boolean isCancelled(JsonNode m) {
        JsonNode t = m.path("payload").path("executionType");
        return CTraderClient.isExecution(t, 5, "ORDER_CANCELLED") || CTraderClient.isExecution(t, 6, "ORDER_EXPIRED");
    }

    private static String normalise(String s) {
        return s == null ? "" : s.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
    }
}
