package com.smtbot.models;

/** Outcome of trying to execute a signal on cTrader. */
public record TradeResult(
        Status status,
        String reason,
        Long positionId,
        Long orderId,
        long volume,
        double lots,
        Double fillPrice,
        double stopLoss,
        double takeProfit,
        double riskAmount,
        double balance,
        boolean protectionAmended) {

    public enum Status { OPENED, SKIPPED, FAILED }

    public static TradeResult skipped(String reason) {
        return new TradeResult(Status.SKIPPED, reason, null, null, 0, 0, null, 0, 0, 0, 0, false);
    }

    public static TradeResult failed(String reason) {
        return new TradeResult(Status.FAILED, reason, null, null, 0, 0, null, 0, 0, 0, 0, false);
    }
}
