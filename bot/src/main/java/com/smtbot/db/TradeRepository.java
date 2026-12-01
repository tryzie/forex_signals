package com.smtbot.db;

import com.smtbot.models.Signal;
import com.smtbot.models.TradeResult;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalLong;

/** All SQL for like_signals and like_trades. */
public final class TradeRepository {

    private final Database db;

    public TradeRepository(Database db) {
        this.db = db;
    }

    /** Inserts the signal. Returns empty when the same signal_key was already received (duplicate alert). */
    public OptionalLong insertSignal(Signal s) throws Exception {
        String sql = """
                INSERT INTO like_signals (signal_key, symbol, side, model, entry_tf, entry_price, stop_loss,
                                          take_profit, rr, htf_time, bar_time, raw_payload)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                ON CONFLICT (signal_key) DO NOTHING
                RETURNING id
                """;
        try (Connection c = db.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, s.signalKey());
            ps.setString(2, s.symbol());
            ps.setString(3, s.side().name());
            ps.setString(4, s.model());
            ps.setString(5, s.entryTf());
            ps.setDouble(6, s.entry());
            ps.setDouble(7, s.stopLoss());
            ps.setDouble(8, s.takeProfit());
            ps.setDouble(9, s.rr());
            ps.setObject(10, utc(s.htfTime()));
            if (s.barTime() > 0) {
                ps.setObject(11, utc(s.barTime()));
            } else {
                ps.setNull(11, Types.TIMESTAMP);
            }
            ps.setString(12, s.rawJson());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? OptionalLong.of(rs.getLong(1)) : OptionalLong.empty();
            }
        }
    }

    public void updateSignalStatus(long signalId, String status, String reason) throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("UPDATE like_signals SET status = ?, status_reason = ? WHERE id = ?")) {
            ps.setString(1, status);
            ps.setString(2, reason);
            ps.setLong(3, signalId);
            ps.executeUpdate();
        }
    }

    public void insertTrade(long signalId, String environment, long accountId, Signal.Side side, TradeResult r) throws Exception {
        String sql = """
                INSERT INTO like_trades (signal_id, environment, account_id, position_id, order_id, side, volume, lots,
                                         fill_price, stop_loss, take_profit, risk_amount, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN')
                ON CONFLICT (position_id) DO NOTHING
                """;
        try (Connection c = db.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, signalId);
            ps.setString(2, environment);
            ps.setLong(3, accountId);
            setLong(ps, 4, r.positionId());
            setLong(ps, 5, r.orderId());
            ps.setString(6, side.name());
            ps.setLong(7, r.volume());
            ps.setDouble(8, r.lots());
            if (r.fillPrice() != null) {
                ps.setDouble(9, r.fillPrice());
            } else {
                ps.setNull(9, Types.NUMERIC);
            }
            ps.setDouble(10, r.stopLoss());
            ps.setDouble(11, r.takeProfit());
            ps.setDouble(12, r.riskAmount());
            ps.executeUpdate();
        }
    }

    /** Marks a position closed. Returns the trade row (side, lots, model) or null if it isn't one of ours. */
    public Map<String, Object> closeTrade(long positionId, Double closePrice, double netProfit) throws Exception {
        String sql = """
                UPDATE like_trades t SET status = 'CLOSED', close_price = ?, net_profit = ?, closed_at = NOW()
                FROM like_signals s
                WHERE t.position_id = ? AND t.status = 'OPEN' AND s.id = t.signal_id
                RETURNING t.side, t.lots, t.fill_price, t.stop_loss, t.take_profit, s.model, s.entry_tf
                """;
        try (Connection c = db.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            if (closePrice != null) {
                ps.setDouble(1, closePrice);
            } else {
                ps.setNull(1, Types.NUMERIC);
            }
            ps.setDouble(2, netProfit);
            ps.setLong(3, positionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                    row.put(rs.getMetaData().getColumnLabel(i), rs.getObject(i));
                }
                return row;
            }
        }
    }

    /** Win / loss totals of closed trades, for the Telegram result message. */
    public int[] winLoss() throws Exception {
        String sql = "SELECT COUNT(*) FILTER (WHERE net_profit > 0), COUNT(*) FILTER (WHERE net_profit <= 0) "
                + "FROM like_trades WHERE status = 'CLOSED'";
        try (Connection c = db.getConnection(); PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return new int[]{rs.getInt(1), rs.getInt(2)};
        }
    }

    /**
     * Epoch ms as a UTC wall-clock value for the TIMESTAMP (no zone) columns. setTimestamp(new Timestamp(ms))
     * would store the JVM's local time instead.
     */
    public static LocalDateTime utc(long epochMs) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneOffset.UTC);
    }

    private static void setLong(PreparedStatement ps, int idx, Long v) throws Exception {
        if (v != null) {
            ps.setLong(idx, v);
        } else {
            ps.setNull(idx, Types.BIGINT);
        }
    }
}
