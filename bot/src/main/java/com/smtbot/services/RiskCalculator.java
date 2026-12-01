package com.smtbot.services;

/**
 * Position sizing so the stop loss costs RISK_PERCENT of the balance.
 *
 * cTrader volumes are in 1/100 of a unit (1.00 lot EURUSD = 100,000 units = 10,000,000).
 * For EURUSD the P/L of one unit is the price move in USD, so
 *   units = riskInUsd / stopDistance.
 */
public final class RiskCalculator {

    private RiskCalculator() {
    }

    /**
     * @param balance          account balance in account currency
     * @param riskPercent      e.g. 1.0
     * @param accountCcyPerUsd 1.0 for a USD account; e.g. 0.92 for EUR (1 USD = 0.92 EUR)
     * @param stopDistance     |entry - stop| in price
     * @return protocol volume rounded down to stepVolume, or 0 if below minVolume
     */
    public static long volume(double balance, double riskPercent, double accountCcyPerUsd, double stopDistance,
                              long minVolume, long maxVolume, long stepVolume) {
        if (balance <= 0 || stopDistance <= 0 || accountCcyPerUsd <= 0) {
            return 0;
        }
        double riskUsd = balance * riskPercent / 100.0 / accountCcyPerUsd;
        double units = riskUsd / stopDistance;
        long step = Math.max(1, stepVolume);
        // Small tolerance so 0.4999999 lots (floating-point noise) is not cut to 0.49.
        long volume = (long) Math.floor(units * 100.0 / step + 1e-6) * step;
        if (volume < minVolume) {
            return 0;
        }
        return maxVolume > 0 ? Math.min(volume, maxVolume) : volume;
    }

    /** Money actually risked by a protocol volume (account currency). */
    public static double riskAmount(long volume, double stopDistance, double accountCcyPerUsd) {
        return volume / 100.0 * stopDistance * accountCcyPerUsd;
    }

    /** Distance in cTrader "relative" units (1/100000 of price), aligned to the symbol's digits. */
    public static long relative(double distance, int digits) {
        long unit = (long) Math.pow(10, Math.max(0, 5 - digits));
        long raw = Math.round(distance * 100_000.0);
        return Math.max(unit, Math.round((double) raw / unit) * unit);
    }

    public static double roundPrice(double price, int digits) {
        double f = Math.pow(10, digits);
        return Math.round(price * f) / f;
    }
}
