package com.smtbot.db;

import com.smtbot.config.AppConfig;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;

/** Connection pool sized from the SLING_RING block, plus schema creation at startup. */
public final class Database implements AutoCloseable {

    private final HikariDataSource dataSource;

    public Database(AppConfig cfg) {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl(cfg.jdbcUrl());
        hc.setUsername(cfg.dbUser);
        hc.setPassword(cfg.dbPassword);
        hc.setPoolName("smt-bot");
        hc.setMinimumIdle(Math.max(1, cfg.poolInitial));
        hc.setMaximumPoolSize(Math.max(cfg.poolMax, cfg.poolInitial));
        hc.setConnectionTimeout(Math.max(250, cfg.findFreeConnMs));
        hc.setIdleTimeout(Math.max(10_000, cfg.downsizeAfterMs));
        // Keepalive must be shorter than maxLifetime (30 min by default).
        hc.setKeepaliveTime(Math.max(30_000, Math.min(cfg.pingAfterMs, 25 * 60_000L)));
        // NOW() defaults and closed_at go into TIMESTAMP (no zone) columns: keep them in UTC like htf_time.
        hc.setConnectionInitSql("SET TIME ZONE 'UTC'");
        this.dataSource = new HikariDataSource(hc);
    }

    public Connection getConnection() throws java.sql.SQLException {
        return dataSource.getConnection();
    }

    public void migrate() throws Exception {
        String sql;
        try (InputStream in = Database.class.getResourceAsStream("/schema.sql")) {
            if (in == null) {
                throw new IllegalStateException("schema.sql missing from the jar");
            }
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (Connection c = getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    @Override
    public void close() {
        dataSource.close();
    }
}
