-- Frozen synthetic v0.4.0-shaped database for the pilot owner migration test.
-- Keep this fixture independent of the application initialization schema.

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

INSERT INTO category_month VALUES ('pilot-owner', '2027-02', 'food', 24000, 20000, 4);
INSERT INTO category_month VALUES ('owner-a', '2027-02', 'food', 100, 50, 1);
INSERT INTO month_actuals VALUES ('pilot-owner', '2027-02', 90000, 19000, 7);
INSERT INTO month_figure_recording VALUES ('pilot-owner', '2027-02', 1, 1);
INSERT INTO planning_settings VALUES ('pilot-owner', '2027-01', 90000, '2/5', 3);
INSERT INTO planning_category VALUES
    ('pilot-owner', '2027-01', 'food', 'Продукты', 'essential', 1, 'amount', '24000', 24000);
INSERT INTO investment_account VALUES (42, 'pilot-owner', 'Вклад');
INSERT INTO savings_product VALUES (42, 'DEPOSIT');
INSERT INTO investment_month VALUES (42, '2027-02', 250000, 1200);
INSERT INTO fire_goal VALUES ('pilot-owner', 'capital', 1000000), ('pilot-owner', 'income', 5000);
INSERT INTO fire_account VALUES (42);
INSERT INTO cash_reconciliation VALUES ('pilot-owner', '2027-02-26', 100000, '0');
INSERT INTO cash_movement VALUES ('pilot-owner', '2027-02', '2027-02-27', '-1500');
