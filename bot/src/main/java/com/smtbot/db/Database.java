package com.smtbot.db;

import com.smtbot.config.AppConfig;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Properties;

/** Connection pool sized from the SLING_RING block, plus schema creation at startup. */
public final class Database implements AutoCloseable {

    private final HikariDataSource dataSource;

    public Database(AppConfig cfg) throws java.sql.SQLException {
        ensureDatabaseExists(cfg);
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

    /**
     * Creates DATABASE_NAME (owned by the conf.xml USERNAME) if it does not exist yet.
     * The user needs the CREATEDB privilege, which scripts/setup_db.sh grants to "bot".
     */
    static void ensureDatabaseExists(AppConfig cfg) throws java.sql.SQLException {
        if (!cfg.dbName.matches("[A-Za-z_][A-Za-z0-9_]{0,62}")) {
            throw new IllegalArgumentException("DATABASE_NAME may only contain letters, digits and _");
        }
        Properties props = new Properties();
        props.setProperty("user", cfg.dbUser);
        props.setProperty("password", cfg.dbPassword);
        String adminUrl = "jdbc:postgresql://" + cfg.dbHost + ":" + cfg.dbPort + "/postgres";
        try (Connection c = DriverManager.getConnection(adminUrl, props);
             PreparedStatement ps = c.prepareStatement("SELECT 1 FROM pg_database WHERE datname = ?")) {
            ps.setString(1, cfg.dbName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return;
                }
            }
            try (Statement st = c.createStatement()) {
                st.execute("CREATE DATABASE \"" + cfg.dbName + "\"");
            }
            System.out.println("Database " + cfg.dbName + " created (owner " + cfg.dbUser + ")");
        } catch (java.sql.SQLException e) {
            if ("42501".equals(e.getSQLState())) {
                throw new java.sql.SQLException("User " + cfg.dbUser + " may not create database " + cfg.dbName
                        + ". Run scripts/setup_db.sh, or create it: sudo -u postgres createdb -O " + cfg.dbUser + " " + cfg.dbName, e);
            }
            throw e;
        }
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
