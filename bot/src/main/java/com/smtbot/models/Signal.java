package com.smtbot.models;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Locale;

/** One SMT + CISD alert sent by the TradingView indicator. */
public record Signal(
        String symbol,
        Side side,
        String model,
        String entryTf,
        double entry,
        double stopLoss,
        double takeProfit,
        double rr,
        Double pineLots,
        long htfTime,
        long barTime,
        long sentAt,
        String smt,
        String rawJson) {

    public enum Side { BUY, SELL }

    /** One buy and one sell per model per higher-timeframe candle. */
    public String signalKey() {
        return symbol + "|" + model + "|" + side + "|" + htfTime;
    }

    public double riskDistance() {
        return Math.abs(entry - stopLoss);
    }

    /**
     * Parses and checks the webhook body. Throws IllegalArgumentException with a
     * readable reason if anything is missing or inconsistent.
     */
    public static Signal parse(JsonNode n, String rawJson) {
        String symbol = text(n, "symbol").toUpperCase(Locale.ROOT);
        Side side;
        try {
            side = Side.valueOf(text(n, "side").toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("side must be BUY or SELL");
        }
        String model = text(n, "model").toUpperCase(Locale.ROOT);
        String entryTf = text(n, "entry_tf");
        double entry = num(n, "entry");
        double sl = num(n, "sl");
        double tp = num(n, "tp");
        double rr = n.path("rr").asDouble(0);
        Double lots = n.hasNonNull("lots") ? n.get("lots").asDouble() : null;
        long htfTime = n.path("htf_time").asLong(0);
        long barTime = n.path("bar_time").asLong(0);
        long sentAt = n.path("sent_at").asLong(0);
        String smt = n.path("smt").asText("").trim();

        // Column sizes in like_signals: longer values would fail the INSERT with a 500 + DB-error broadcast.
        maxLen("symbol", symbol, 20);
        maxLen("model", model, 20);
        maxLen("entry_tf", entryTf, 10);
        maxLen("smt", smt, 200);
        if (!(rr >= 0 && rr < 1_000_000)) {
            throw new IllegalArgumentException("rr is out of range");
        }
        if (htfTime <= 0) {
            throw new IllegalArgumentException("htf_time is missing");
        }
        if (side == Side.BUY && !(sl < entry && entry < tp)) {
            throw new IllegalArgumentException("BUY needs SL < entry < TP");
        }
        if (side == Side.SELL && !(tp < entry && entry < sl)) {
            throw new IllegalArgumentException("SELL needs TP < entry < SL");
        }
        return new Signal(symbol, side, model, entryTf, entry, sl, tp, rr, lots, htfTime, barTime, sentAt, smt, rawJson);
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        if (v == null || v.isNull() || v.asText().isBlank()) {
            throw new IllegalArgumentException(field + " is missing");
        }
        return v.asText().trim();
    }

    private static void maxLen(String field, String v, int max) {
        if (v.length() > max) {
            throw new IllegalArgumentException(field + " is longer than " + max + " characters");
        }
    }

    private static double num(JsonNode n, String field) {
        JsonNode v = n.get(field);
        if (v == null || !v.isNumber()) {
            throw new IllegalArgumentException(field + " must be a number");
        }
        double d = v.asDouble();
        if (!(d > 0) || d >= 1e9) { // NUMERIC(15, 6)
            throw new IllegalArgumentException(field + " must be a positive number");
        }
        return d;
    }
}
