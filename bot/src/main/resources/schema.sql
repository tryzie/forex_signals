-- ============================================================
--  SMT + CISD bot schema. Run automatically at startup; safe to re-run.
-- ============================================================

CREATE OR REPLACE FUNCTION fn_set_date_updated()
RETURNS TRIGGER AS $$
BEGIN
    NEW.date_updated = NOW();
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

-- ------------------------------------------------------------
--  like_signals: every alert received from TradingView
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS like_signals (
    id              BIGSERIAL       PRIMARY KEY,
    signal_key      VARCHAR(120)    NOT NULL UNIQUE,
    symbol          VARCHAR(20)     NOT NULL,
    side            VARCHAR(4)      NOT NULL CHECK (side IN ('BUY', 'SELL')),
    model           VARCHAR(20)     NOT NULL,
    entry_tf        VARCHAR(10)     NOT NULL,
    entry_price     NUMERIC(15, 6)  NOT NULL,
    stop_loss       NUMERIC(15, 6)  NOT NULL,
    take_profit     NUMERIC(15, 6)  NOT NULL,
    rr              NUMERIC(8, 2),
    htf_time        TIMESTAMP       NOT NULL,
    bar_time        TIMESTAMP,
    status          VARCHAR(20)     NOT NULL DEFAULT 'RECEIVED',
    status_reason   TEXT,
    raw_payload     JSONB,
    date_created    TIMESTAMP       NOT NULL DEFAULT NOW(),
    date_updated    TIMESTAMP       NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_like_signals_status       ON like_signals(status);
CREATE INDEX IF NOT EXISTS idx_like_signals_date_created ON like_signals(date_created);

DROP TRIGGER IF EXISTS trg_like_signals_date_updated ON like_signals;
CREATE TRIGGER trg_like_signals_date_updated
BEFORE UPDATE ON like_signals
FOR EACH ROW EXECUTE FUNCTION fn_set_date_updated();

-- ------------------------------------------------------------
--  like_trades: orders the bot placed on cTrader
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS like_trades (
    id              BIGSERIAL       PRIMARY KEY,
    signal_id       BIGINT          NOT NULL,
    environment     VARCHAR(10)     NOT NULL,
    account_id      BIGINT          NOT NULL,
    position_id     BIGINT          UNIQUE,
    order_id        BIGINT,
    side            VARCHAR(4)      NOT NULL,
    volume          BIGINT          NOT NULL,
    lots            NUMERIC(10, 2)  NOT NULL,
    fill_price      NUMERIC(15, 6),
    stop_loss       NUMERIC(15, 6)  NOT NULL,
    take_profit     NUMERIC(15, 6)  NOT NULL,
    risk_amount     NUMERIC(15, 2)  NOT NULL,
    status          VARCHAR(20)     NOT NULL DEFAULT 'OPEN',
    close_price     NUMERIC(15, 6),
    net_profit      NUMERIC(15, 2),
    closed_at       TIMESTAMP,
    date_created    TIMESTAMP       NOT NULL DEFAULT NOW(),
    date_updated    TIMESTAMP       NOT NULL DEFAULT NOW(),

    CONSTRAINT fk_like_trades_like_signals
        FOREIGN KEY (signal_id) REFERENCES like_signals(id)
);

CREATE INDEX IF NOT EXISTS idx_like_trades_signal_id ON like_trades(signal_id);
CREATE INDEX IF NOT EXISTS idx_like_trades_status    ON like_trades(status);

DROP TRIGGER IF EXISTS trg_like_trades_date_updated ON like_trades;
CREATE TRIGGER trg_like_trades_date_updated
BEFORE UPDATE ON like_trades
FOR EACH ROW EXECUTE FUNCTION fn_set_date_updated();
