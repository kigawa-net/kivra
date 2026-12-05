-- V69: the last USD/JPY rate fetched from the reference API (Frankfurter). The refresher writes one row per fetch and the
-- cost converter reads the newest one. The env values (KIVRA_FX_USD_JPY / KIVRA_FX_AS_OF) stay as the seed and the manual
-- override: whichever as-of is newer wins, so an operator's env change is still respected.
CREATE TABLE fx_rate (
    id         BIGINT       NOT NULL AUTO_INCREMENT,
    usd_jpy    DECIMAL(12, 4) NOT NULL,                      -- the reference rate itself (before the margins)
    as_of      DATE         NOT NULL,                        -- the reference date reported by the source
    fetched_at DATETIME(6)  NOT NULL,                        -- when this row was written (UTC)
    source     VARCHAR(32)  NOT NULL,                        -- fixed code, e.g. FRANKFURTER
    PRIMARY KEY (id),
    INDEX ix_fx_rate_as_of (as_of, id)
);
