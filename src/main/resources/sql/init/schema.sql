CREATE TABLE IF NOT EXISTS category (
    code TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    display_order INTEGER NOT NULL UNIQUE
) STRICT;

-- Reserve the original catalogue keys for recorded March fixture databases.
INSERT INTO category (code, name, display_order) VALUES
    ('housing', 'Жильё', 1),
    ('food', 'Продукты', 2),
    ('health', 'Здоровье', 3),
    ('leisure', 'Развлечения', 4),
    ('travel', 'Путешествия', 5)
ON CONFLICT (code) DO NOTHING;

CREATE TABLE IF NOT EXISTS category_month (
    owner TEXT NOT NULL,
    period TEXT NOT NULL,
    category TEXT NOT NULL REFERENCES category(code),
    plan INTEGER NOT NULL,
    actual INTEGER NOT NULL,
    revision INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (owner, period, category)
) STRICT;

-- Actual-only and settings-derived rows retain their plan snapshots for balances.
-- The settings or a historical rate determines the annual projection.
-- Older databases stored a blank historical rate and an explicit zero identically.
-- Keep each unmarked legacy rate, including zero, until the owner corrects it.
CREATE TABLE IF NOT EXISTS category_month_inherited_plan (
    owner TEXT NOT NULL,
    period TEXT NOT NULL,
    category TEXT NOT NULL,
    PRIMARY KEY (owner, period, category),
    FOREIGN KEY (owner, period, category) REFERENCES category_month(owner, period, category)
        ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED
) STRICT;

CREATE TABLE IF NOT EXISTS month_actuals (
    owner TEXT NOT NULL,
    period TEXT NOT NULL,
    income INTEGER NOT NULL,
    contributions INTEGER NOT NULL,
    revision INTEGER NOT NULL,
    PRIMARY KEY (owner, period)
) STRICT;

CREATE TABLE IF NOT EXISTS month_figure_recording (
    owner TEXT NOT NULL,
    period TEXT NOT NULL,
    income_recorded INTEGER NOT NULL,
    contributions_recorded INTEGER NOT NULL,
    PRIMARY KEY (owner, period),
    FOREIGN KEY (owner, period) REFERENCES month_actuals(owner, period)
) STRICT;

CREATE TABLE IF NOT EXISTS planning_settings (
    owner TEXT NOT NULL,
    since TEXT NOT NULL,
    income INTEGER NOT NULL,
    target TEXT NOT NULL,
    revision INTEGER NOT NULL,
    PRIMARY KEY (owner, since)
) STRICT;

CREATE TABLE IF NOT EXISTS planning_category (
    owner TEXT NOT NULL,
    since TEXT NOT NULL,
    category TEXT NOT NULL REFERENCES category(code),
    name TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('essential', 'discretionary')),
    addition_order INTEGER NOT NULL,
    unit TEXT NOT NULL,
    value TEXT NOT NULL,
    plan INTEGER NOT NULL,
    PRIMARY KEY (owner, since, category),
    UNIQUE (owner, since, addition_order),
    FOREIGN KEY (owner, since) REFERENCES planning_settings(owner, since)
) STRICT;

-- The legacy inference is needed only when migrating a database that predates the markers.
CREATE TEMP TABLE migrate_legacy_rollover AS
SELECT 1 WHERE NOT EXISTS (
    SELECT 1 FROM sqlite_schema WHERE type = 'table' AND name = 'planning_category_rollover_copy'
);

CREATE TABLE IF NOT EXISTS planning_category_rollover_copy (
    owner TEXT NOT NULL,
    since TEXT NOT NULL,
    category TEXT NOT NULL,
    PRIMARY KEY (owner, since, category),
    FOREIGN KEY (owner, since, category) REFERENCES planning_category(owner, since, category) ON DELETE CASCADE
) STRICT;

-- An untouched January rollover advanced the revision once and created no month row.
-- A saved monthly rate, including zero, remains explicit until corrected in History.
INSERT INTO planning_category_rollover_copy (owner, since, category)
SELECT p.owner, p.since, p.category FROM planning_category p
  JOIN planning_settings jan ON jan.owner = p.owner AND jan.since = p.since
  JOIN planning_settings prev ON prev.owner = p.owner AND prev.since = (
      SELECT max(since) FROM planning_settings WHERE owner = p.owner AND since < p.since
  )
  JOIN planning_category old ON old.owner = prev.owner AND old.since = prev.since AND old.category = p.category
 WHERE EXISTS (SELECT 1 FROM migrate_legacy_rollover) AND substr(p.since, 6, 2) = '01'
   AND jan.revision = prev.revision + 1
   AND old.kind = p.kind AND old.unit = p.unit AND old.value = p.value
   AND jan.income = prev.income AND jan.target = prev.target AND old.plan = p.plan
   AND NOT EXISTS (SELECT 1 FROM category_month m WHERE m.owner = p.owner
                    AND m.period = p.since AND m.category = p.category)
ON CONFLICT DO NOTHING;

CREATE TABLE IF NOT EXISTS planning_automatic_category_rate (
    owner TEXT NOT NULL,
    since TEXT NOT NULL,
    category TEXT NOT NULL,
    PRIMARY KEY (owner, since, category),
    FOREIGN KEY (owner, since, category) REFERENCES planning_category(owner, since, category) ON DELETE CASCADE
) STRICT;

-- Recalculated essential rates can differ from December while still being automatic.
INSERT INTO planning_automatic_category_rate (owner, since, category)
SELECT jan.owner, jan.since, p.category FROM planning_settings jan
  JOIN planning_category p ON p.owner = jan.owner AND p.since = jan.since
  JOIN planning_settings prev ON prev.owner = jan.owner AND prev.since = (
      SELECT max(since) FROM planning_settings WHERE owner = jan.owner AND since < jan.since
  )
 WHERE EXISTS (SELECT 1 FROM migrate_legacy_rollover) AND substr(jan.since, 6, 2) = '01'
   AND jan.revision = prev.revision + 1
   AND jan.income = prev.income AND jan.target = prev.target
   AND NOT EXISTS (SELECT 1 FROM category_month m WHERE m.owner = jan.owner AND m.period = jan.since)
ON CONFLICT DO NOTHING;

-- Earlier snapshots recorded automatic provenance for all categories in a settings save.
CREATE TABLE IF NOT EXISTS planning_automatic_rollover (
    owner TEXT NOT NULL, since TEXT NOT NULL, PRIMARY KEY (owner, since)
) STRICT;
INSERT OR IGNORE INTO planning_automatic_category_rate (owner, since, category)
SELECT p.owner, p.since, p.category FROM planning_automatic_rollover a
  JOIN planning_category p ON p.owner = a.owner AND p.since = a.since;
DROP TABLE planning_automatic_rollover;

DROP TABLE temp.migrate_legacy_rollover;

-- A backdated history edit must preserve a category's already established start.
CREATE TABLE IF NOT EXISTS category_plan_inception (
    owner TEXT NOT NULL,
    category TEXT NOT NULL REFERENCES category(code),
    since TEXT NOT NULL,
    PRIMARY KEY (owner, category)
) STRICT;

-- For upgraded owners, a pre-settings rate is evidence that a reserved category
-- was already used. Inherited plan snapshots supply no such evidence.
CREATE VIEW IF NOT EXISTS inferred_category_plan_inception AS
SELECT f.owner, f.category, f.since FROM (
    SELECT owner, category, min(since) AS since FROM planning_category GROUP BY owner, category
) f
WHERE f.category NOT IN ('housing', 'food', 'health', 'leisure', 'travel')
   OR (f.since > (SELECT min(since) FROM planning_settings WHERE owner = f.owner)
       AND NOT EXISTS (
           SELECT 1 FROM category_month m
            WHERE m.owner = f.owner AND m.category = f.category AND m.period < f.since
              AND NOT EXISTS (SELECT 1 FROM category_month_inherited_plan i
                               WHERE i.owner = m.owner AND i.period = m.period AND i.category = m.category)
       ));

CREATE TABLE IF NOT EXISTS investment_account (
    id INTEGER PRIMARY KEY,
    owner TEXT NOT NULL,
    name TEXT NOT NULL,
    UNIQUE (owner, name)
) STRICT;

CREATE TABLE IF NOT EXISTS savings_product (
    account_id INTEGER PRIMARY KEY REFERENCES investment_account(id),
    kind TEXT NOT NULL CHECK (kind IN ('DEPOSIT', 'SAVINGS'))
) STRICT;

CREATE TABLE IF NOT EXISTS investment_month (
    account_id INTEGER NOT NULL REFERENCES investment_account(id),
    period TEXT NOT NULL,
    closing_value INTEGER NOT NULL,
    credited_income INTEGER NOT NULL,
    PRIMARY KEY (account_id, period)
) STRICT;

CREATE TABLE IF NOT EXISTS fire_goal (
    owner TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('capital', 'income')),
    amount INTEGER NOT NULL CHECK (amount > 0),
    PRIMARY KEY (owner, kind)
) STRICT;

CREATE TABLE IF NOT EXISTS fire_account (
    account_id INTEGER PRIMARY KEY REFERENCES investment_account(id)
) STRICT;

CREATE TABLE IF NOT EXISTS cash_reconciliation (
    owner TEXT PRIMARY KEY,
    reference_date TEXT NOT NULL,
    card_balance INTEGER NOT NULL,
    later_movement TEXT NOT NULL
) STRICT;

CREATE TABLE IF NOT EXISTS cash_movement (
    owner TEXT NOT NULL,
    period TEXT NOT NULL,
    effective_date TEXT NOT NULL,
    amount TEXT NOT NULL
) STRICT;

CREATE INDEX IF NOT EXISTS cash_movement_lookup ON cash_movement (owner, period, effective_date);

CREATE TABLE IF NOT EXISTS investment_transaction (
    id INTEGER PRIMARY KEY,
    account_id INTEGER NOT NULL REFERENCES investment_account(id),
    operation_date TEXT NOT NULL,
    type TEXT NOT NULL CHECK (type IN ('BUY', 'SELL', 'TRANSFER_IN', 'TRANSFER_OUT',
        'DIVIDEND', 'COUPON', 'INTEREST', 'TAX', 'COMMISSION')),
    instrument TEXT NOT NULL,
    units TEXT NOT NULL,
    unit_price TEXT NOT NULL,
    amount TEXT NOT NULL,
    currency TEXT NOT NULL,
    fee TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS investment_transaction_account_date
    ON investment_transaction (account_id, operation_date DESC, id DESC);

CREATE TABLE IF NOT EXISTS investment_trade_import (
    id INTEGER PRIMARY KEY,
    account_id INTEGER NOT NULL REFERENCES investment_account(id),
    source_key TEXT NOT NULL,
    source_row TEXT NOT NULL,
    reason TEXT NOT NULL,
    transaction_id INTEGER UNIQUE REFERENCES investment_transaction(id)
);

CREATE UNIQUE INDEX IF NOT EXISTS investment_trade_import_accepted_key
    ON investment_trade_import (account_id, source_key) WHERE reason = 'accepted';

CREATE TABLE IF NOT EXISTS fx_publication (
    effective_date TEXT PRIMARY KEY,
    usd TEXT NOT NULL,
    eur TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS fx_refresh (
    requested_date TEXT PRIMARY KEY,
    effective_date TEXT NOT NULL REFERENCES fx_publication(effective_date),
    refreshed_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS investment_transaction_fx (
    transaction_id INTEGER PRIMARY KEY REFERENCES investment_transaction(id) ON DELETE CASCADE,
    rate TEXT NOT NULL,
    effective_date TEXT NOT NULL,
    source TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS investment_stock_refresh (
    account_id INTEGER PRIMARY KEY REFERENCES investment_account(id) ON DELETE CASCADE,
    succeeded_at TEXT,
    positions TEXT NOT NULL DEFAULT '[]',
    failed INTEGER NOT NULL CHECK (failed IN (0, 1))
);

-- Successful identity-aware snapshots already contain the positions at refresh time.
CREATE TABLE IF NOT EXISTS investment_identified_refresh (
    account_id INTEGER PRIMARY KEY REFERENCES investment_stock_refresh(account_id) ON DELETE CASCADE,
    succeeded_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS investment_closing_date (
    account_id INTEGER NOT NULL,
    period TEXT NOT NULL,
    valuation_date TEXT NOT NULL,
    PRIMARY KEY (account_id, period),
    FOREIGN KEY (account_id, period) REFERENCES investment_month(account_id, period) ON DELETE CASCADE
) STRICT;

CREATE TABLE IF NOT EXISTS investment_closing_fx (
    account_id INTEGER NOT NULL REFERENCES investment_account(id),
    period TEXT NOT NULL,
    valuation_date TEXT NOT NULL,
    currency TEXT NOT NULL,
    amount TEXT NOT NULL,
    rate TEXT,
    effective_date TEXT,
    source TEXT,
    PRIMARY KEY (account_id, period, currency)
);

CREATE TABLE IF NOT EXISTS registered_account (
    owner TEXT PRIMARY KEY NOT NULL,
    username TEXT NOT NULL UNIQUE,
    password_hash TEXT NOT NULL,
    recovery_hash TEXT NOT NULL UNIQUE,
    session_version INTEGER NOT NULL DEFAULT 0,
    privacy_notice TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS budget_actual_fx (
    owner TEXT NOT NULL,
    period TEXT NOT NULL,
    field TEXT NOT NULL,
    currency TEXT NOT NULL,
    amount TEXT NOT NULL,
    rate TEXT,
    effective_date TEXT,
    source TEXT,
    PRIMARY KEY (owner, period, field, currency)
);

CREATE TABLE IF NOT EXISTS cash_unpriced_movement (
    owner TEXT NOT NULL,
    period TEXT NOT NULL,
    effective_date TEXT NOT NULL,
    currency TEXT NOT NULL,
    amount TEXT NOT NULL
) STRICT;
CREATE INDEX IF NOT EXISTS cash_unpriced_lookup ON cash_unpriced_movement (owner, period, effective_date);

CREATE TABLE IF NOT EXISTS investment_opening (
    account_id INTEGER PRIMARY KEY REFERENCES investment_account(id),
    position_date TEXT NOT NULL,
    value INTEGER NOT NULL CHECK (value >= 0)
) STRICT;

CREATE VIEW IF NOT EXISTS investment_valuation AS
SELECT account_id, period, closing_value, NULL AS opening_date FROM investment_month
UNION ALL
SELECT o.account_id, substr(o.position_date, 1, 7), o.value, o.position_date
  FROM investment_opening o
 WHERE NOT EXISTS (
    SELECT 1 FROM investment_month m
     WHERE m.account_id = o.account_id AND m.period = substr(o.position_date, 1, 7)
 );

CREATE TABLE IF NOT EXISTS account_preferences (
    owner TEXT PRIMARY KEY,
    language TEXT NOT NULL CHECK (language IN ('ru', 'en'))
) STRICT;

CREATE TABLE IF NOT EXISTS fire_exposure_mapping (
    owner TEXT NOT NULL, instrument TEXT NOT NULL, effective TEXT NOT NULL,
    source TEXT NOT NULL, direct TEXT NOT NULL, classes TEXT NOT NULL, factors TEXT NOT NULL,
    PRIMARY KEY (owner, instrument, effective)
);

CREATE TABLE IF NOT EXISTS investment_transaction_instrument_type (
    transaction_id INTEGER PRIMARY KEY REFERENCES investment_transaction(id) ON DELETE CASCADE,
    instrument_type TEXT NOT NULL
) STRICT;

CREATE TABLE IF NOT EXISTS fire_exposure_currency (
    owner TEXT NOT NULL, instrument TEXT NOT NULL, effective TEXT NOT NULL, weights TEXT NOT NULL,
    PRIMARY KEY (owner, instrument, effective),
    FOREIGN KEY (owner, instrument, effective) REFERENCES fire_exposure_mapping(owner, instrument, effective)
        ON DELETE CASCADE
) STRICT;

-- Confirmed ticker aliases keep a saved disclosure attached when the directory is offline.
CREATE TABLE IF NOT EXISTS fire_dated_alias (
    owner TEXT NOT NULL, ticker TEXT NOT NULL, trade_date TEXT NOT NULL, instrument TEXT NOT NULL,
    PRIMARY KEY (owner, ticker, trade_date)
) STRICT;

CREATE TABLE IF NOT EXISTS investment_verified_quote (
    account_id INTEGER NOT NULL REFERENCES investment_account(id) ON DELETE CASCADE,
    instrument TEXT NOT NULL, trade_date TEXT NOT NULL, evidence TEXT NOT NULL,
    PRIMARY KEY (account_id, instrument, trade_date)
) STRICT;

CREATE TABLE IF NOT EXISTS bond_coupon_schedule (
    account_id INTEGER NOT NULL REFERENCES investment_account(id) ON DELETE CASCADE,
    instrument TEXT NOT NULL,
    payment_date TEXT NOT NULL,
    record_date TEXT NOT NULL,
    coupon_per_unit TEXT NOT NULL,
    currency TEXT NOT NULL,
    day_count TEXT NOT NULL,
    settled_units TEXT,
    PRIMARY KEY (account_id, instrument, payment_date)
);
