package org.financelab.budget;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
class InvestmentLedger {
    enum Type {
        BUY(true, false),
        SELL(true, true),
        TRANSFER_IN(false, true),
        TRANSFER_OUT(false, false),
        DIVIDEND(false, true),
        COUPON(false, true),
        INTEREST(false, true),
        TAX(false, false),
        COMMISSION(false, false);

        private final boolean trade;
        private final boolean inflow;

        Type(boolean trade, boolean inflow) {
            this.trade = trade;
            this.inflow = inflow;
        }

        public String label() { return InterfaceLanguage.text("ledger.type." + name()); }
        boolean trade() { return trade; }
        boolean transfer() { return this == TRANSFER_IN || this == TRANSFER_OUT; }
    }

    record Entry(long id, String date, Type type, String instrument, String units,
                 String unitPrice, String amount, String currency, String fee, String instrumentType) {
        Entry(long id, String date, Type type, String instrument, String units,
              String unitPrice, String amount, String currency, String fee) {
            this(id, date, type, instrument, units, unitPrice, amount, currency, fee, "unknown");
        }

        public Map<String, String> fields() {
            return Map.of("date", date, "type", type.name(), "instrument", instrument, "units", units,
                    "unitPrice", unitPrice, "amount", amount, "currency", currency, "fee", fee, "instrumentType", instrumentType);
        }

        BigDecimal gross() {
            return type.trade() ? new BigDecimal(units).multiply(new BigDecimal(unitPrice)) : new BigDecimal(amount);
        }

        public String cashChange() {
            return decimalText(netCash());
        }

        BigDecimal netCash() {
            BigDecimal signed = type.inflow ? gross() : gross().negate();
            return signed.subtract(fee.isEmpty() ? BigDecimal.ZERO : new BigDecimal(fee));
        }
    }

    record Snapshot(String period, long closingValue, long creditedIncome) {}

    record MonthlyMovement(BigDecimal net, BigDecimal payouts, BigDecimal transfers) {
        private static final MonthlyMovement ZERO = new MonthlyMovement(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);

        static MonthlyMovement of(Entry entry) {
            BigDecimal payout = switch (entry.type()) {
                case DIVIDEND, COUPON, INTEREST -> new BigDecimal(entry.amount());
                default -> BigDecimal.ZERO;
            };
            BigDecimal transfer = switch (entry.type()) {
                case TRANSFER_IN -> new BigDecimal(entry.amount());
                case TRANSFER_OUT -> new BigDecimal(entry.amount()).negate();
                default -> BigDecimal.ZERO;
            };
            return new MonthlyMovement(entry.netCash(), payout, transfer);
        }

        MonthlyMovement plus(MonthlyMovement other) {
            return new MonthlyMovement(sum(net, other.net), sum(payouts, other.payouts), sum(transfers, other.transfers));
        }

        private static BigDecimal sum(BigDecimal left, BigDecimal right) {
            return left == null || right == null ? null : left.add(right);
        }

        MonthlyMovement rubles(ExchangeRates.Rate rate) {
            return new MonthlyMovement(convert(net, rate), convert(payouts, rate), convert(transfers, rate));
        }

        private static BigDecimal convert(BigDecimal value, ExchangeRates.Rate rate) {
            if (value.signum() == 0) return BigDecimal.ZERO;
            return rate == null ? null : ExchangeRates.money(rate.convert(value));
        }

        public String netText() { return decimalText(net); }
        public String payoutsText() { return decimalText(payouts); }
        public String transfersText() { return decimalText(transfers); }
    }

    record MonthlyMovements(Map<String, MonthlyMovement> original, MonthlyMovement rubles) {}

    static MonthlyMovements movements(List<Entry> entries, YearMonth month, Map<Long, Historical> historical) {
        var original = new TreeMap<String, MonthlyMovement>();
        var rubles = MonthlyMovement.ZERO;
        String prefix = month + "-";
        for (Entry entry : entries) {
            if (entry.date().startsWith(prefix)) {
                var movement = MonthlyMovement.of(entry);
                original.merge(entry.currency(), movement, MonthlyMovement::plus);
                rubles = rubles.plus(movement.rubles(historical.get(entry.id()).rate()));
            }
        }
        return new MonthlyMovements(original, rubles);
    }

    private static String decimalText(BigDecimal amount) {
        return amount.stripTrailingZeros().toPlainString();
    }

    record Historical(ExchangeRates.Rate rate, BigDecimal total) {}

    record Opening(LocalDate date, long value) {}
    record ImportedTrade(String sourceRow, String reason, long transactionId) {}
    record OverviewHistory(List<Entry> entries, LocalDate latestOpening, boolean unknownOpeningComposition) {}
    record IncomeKey(long accountId, YearMonth month) {}
    record Payout(BigDecimal rubles) {
        Payout plus(Payout other) {
            return new Payout(rubles == null || other.rubles == null ? null : rubles.add(other.rubles));
        }
    }

    private final JdbcClient jdbc;

    private final ExposureMappings mappings;

    InvestmentLedger(JdbcClient jdbc, ExposureMappings mappings) {
        this.jdbc = jdbc;
        this.mappings = mappings;
    }

    Optional<String> accountName(String owner, long accountId) {
        return jdbc.sql("SELECT name FROM investment_account WHERE owner = ? AND id = ?")
                .params(owner, accountId).query(String.class).optional();
    }

    Optional<Opening> opening(String owner, long accountId) {
        return jdbc.sql("""
                SELECT o.position_date, o.value FROM investment_opening o
                JOIN investment_account a ON a.id = o.account_id
                WHERE a.owner = ? AND a.id = ?
                """).params(owner, accountId)
                .query((rs, index) -> new Opening(LocalDate.parse(rs.getString(1)), rs.getLong(2))).optional();
    }

    boolean saveOpening(String owner, long accountId, Opening opening) {
        return jdbc.sql("""
                INSERT INTO investment_opening (account_id, position_date, value)
                SELECT id, ?, ? FROM investment_account WHERE owner = ? AND id = ?
                ON CONFLICT (account_id) DO UPDATE SET position_date = excluded.position_date, value = excluded.value
                """).params(opening.date().toString(), opening.value(), owner, accountId).update() == 1;
    }

    Map<IncomeKey, Payout> income(String owner, YearMonth first, YearMonth last) {
        var totals = new HashMap<IncomeKey, Payout>();
        jdbc.sql("""
                SELECT t.account_id, t.operation_date, t.amount, t.currency, fx.rate
                  FROM investment_transaction t
                  JOIN investment_account a ON a.id = t.account_id
                  LEFT JOIN investment_opening o ON o.account_id = a.id
                  LEFT JOIN investment_transaction_fx fx ON fx.transaction_id = t.id
                 WHERE a.owner = ? AND t.operation_date BETWEEN ? AND ?
                   AND (o.position_date IS NULL OR t.operation_date > o.position_date)
                   AND t.type IN ('DIVIDEND', 'COUPON', 'INTEREST')
                """).params(owner, first.atDay(1).toString(), last.atEndOfMonth().toString())
                .query(rs -> {
                    var key = new IncomeKey(rs.getLong(1), YearMonth.parse(rs.getString(2).substring(0, 7)));
                    var amount = new BigDecimal(rs.getString("amount"));
                    String rate = rs.getString("rate");
                    BigDecimal rubles = "RUB".equals(rs.getString("currency")) ? amount
                            : rate == null ? null : ExchangeRates.money(amount.multiply(new BigDecimal(rate)));
                    totals.merge(key, new Payout(rubles), Payout::plus);
                });
        return totals;
    }

    Optional<Snapshot> latestSnapshot(String owner, long accountId, YearMonth month) {
        return jdbc.sql("""
                SELECT m.period, m.closing_value, m.credited_income
                FROM investment_month m JOIN investment_account a ON a.id = m.account_id
                WHERE a.owner = ? AND a.id = ? AND m.period <= ?
                ORDER BY m.period DESC LIMIT 1
                """).params(owner, accountId, month.toString())
                .query((rs, index) -> new Snapshot(rs.getString("period"), rs.getLong("closing_value"),
                        rs.getLong("credited_income"))).optional();
    }

    boolean hasReportedCapitalBefore(String owner, long accountId, LocalDate firstTrade) {
        return jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM investment_month m
                    JOIN investment_account a ON a.id = m.account_id
                    LEFT JOIN investment_closing_date d USING (account_id, period)
                    WHERE a.owner = :owner AND a.id = :account AND
                        coalesce(d.valuation_date, (SELECT min(f.valuation_date) FROM investment_closing_fx f
                            WHERE f.account_id = m.account_id AND f.period = m.period),
                            date(m.period || '-01', '+1 month', '-1 day')) < :firstTrade
                    AND (m.closing_value != 0 OR EXISTS (SELECT 1 FROM investment_closing_fx f
                        WHERE f.account_id = m.account_id AND f.period = m.period AND CAST(f.amount AS NUMERIC) != 0)))
                """).param("owner", owner).param("account", accountId).param("firstTrade", firstTrade.toString())
                .query(Integer.class).single() != 0;
    }

    List<Entry> read(String owner, long accountId) {
        return jdbc.sql("""
                SELECT t.*, it.instrument_type FROM investment_transaction t
                LEFT JOIN investment_transaction_instrument_type it ON it.transaction_id = t.id
                JOIN investment_account a ON a.id = t.account_id
                WHERE a.owner = ? AND a.id = ?
                ORDER BY t.operation_date DESC, t.id DESC
                """).params(owner, accountId).query((rs, index) -> entry(rs)).list();
    }

    Optional<BigDecimal> couponUnits(String owner, long accountId, String instrument, LocalDate recordDate) {
        return read(owner, accountId).stream()
                .filter(entry -> entry.type().trade()
                        && MoexQuotes.holdingKey(entry.instrument()).equals(instrument)
                        && !LocalDate.parse(entry.date()).isAfter(recordDate))
                .map(entry -> {
                    var units = new BigDecimal(entry.units());
                    return entry.type() == Type.SELL ? units.negate() : units;
                })
                .reduce(BigDecimal::add)
                .filter(units -> units.signum() >= 0)
                .map(BigDecimal::stripTrailingZeros);
    }

    OverviewHistory overviewHistory(String owner, Long accountId, LocalDate date) {
        var statement = jdbc.sql("""
                SELECT t.*, it.instrument_type, o.position_date, o.value AS opening_value,
                       o.account_id IS NULL AND EXISTS (
                           SELECT 1 FROM investment_month m WHERE m.account_id = a.id
                       ) AS missing_opening
                  FROM investment_account a
                  LEFT JOIN investment_opening o ON o.account_id = a.id AND o.position_date <= :date
                  LEFT JOIN investment_transaction t ON t.account_id = a.id AND t.operation_date <= :date
                       AND (o.position_date IS NULL OR t.operation_date > o.position_date)
                  LEFT JOIN investment_transaction_instrument_type it ON it.transaction_id = t.id
                 WHERE a.owner = :owner
                """ + (accountId == null ? "" : " AND a.id = :accountId")
                + " ORDER BY t.operation_date DESC, t.id DESC")
                .param("owner", owner).param("date", date.toString());
        if (accountId != null) statement.param("accountId", accountId);
        return statement.query(rs -> {
            var entries = new ArrayList<Entry>();
            LocalDate latestOpening = null;
            boolean unknownComposition = false;
            while (rs.next()) {
                unknownComposition |= rs.getBoolean("missing_opening");
                if (rs.getString("position_date") != null) {
                    var opening = LocalDate.parse(rs.getString("position_date"));
                    if (latestOpening == null || opening.isAfter(latestOpening)) latestOpening = opening;
                    unknownComposition |= rs.getLong("opening_value") != 0;
                }
                if (rs.getString("operation_date") != null) entries.add(entry(rs));
            }
            return new OverviewHistory(entries, latestOpening, unknownComposition);
        });
    }

    private static Entry entry(ResultSet rs) throws SQLException {
        return new Entry(rs.getLong("id"), rs.getString("operation_date"),
                Type.valueOf(rs.getString("type")), rs.getString("instrument"), rs.getString("units"),
                rs.getString("unit_price"), rs.getString("amount"), rs.getString("currency"), rs.getString("fee"),
                java.util.Objects.requireNonNullElse(rs.getString("instrument_type"), "unknown"));
    }

    @Transactional
    boolean add(String owner, long accountId, Entry entry, ExchangeRates.Rate rate) {
        return add(owner, accountId, entry, rate, null);
    }

    @Transactional
    boolean add(String owner, long accountId, Entry entry, ExchangeRates.Rate rate, String identity) {
        return insert(owner, accountId, entry, rate, identity).isPresent();
    }

    List<ImportedTrade> importedTrades(String owner, long accountId) {
        return jdbc.sql("""
                SELECT i.source_row, i.reason, COALESCE(i.transaction_id, 0)
                  FROM investment_trade_import i JOIN investment_account a ON a.id = i.account_id
                 WHERE a.owner = ? AND a.id = ? ORDER BY i.id DESC
                """).params(owner, accountId)
                .query((rs, index) -> new ImportedTrade(rs.getString(1), rs.getString(2), rs.getLong(3))).list();
    }

    @Transactional
    boolean importTrade(String owner, long accountId, String key, String row, String reason,
                        Entry entry, ExchangeRates.Rate rate) {
        var source = jdbc.sql("""
                INSERT INTO investment_trade_import (account_id, source_key, source_row, reason)
                SELECT a.id, :key, :row,
                       CASE WHEN EXISTS (
                           SELECT 1 FROM investment_trade_import i
                            WHERE i.account_id = a.id AND i.source_key = :key AND i.reason = 'accepted'
                       ) THEN 'duplicate' ELSE :reason END
                  FROM investment_account a WHERE a.owner = :owner AND a.id = :accountId
                RETURNING id, reason
                """).param("key", key).param("row", row).param("reason", reason)
                .param("owner", owner).param("accountId", accountId)
                .query((rs, index) -> Map.entry(rs.getLong(1), rs.getString(2))).optional();
        if (source.isEmpty()) return false;
        var imported = source.get();
        if (imported.getValue().equals("accepted")) {
            long transactionId = insert(owner, accountId, entry, rate, null).orElseThrow();
            jdbc.sql("UPDATE investment_trade_import SET transaction_id = ? WHERE id = ?")
                    .params(transactionId, imported.getKey()).update();
        }
        return true;
    }

    private Optional<Long> insert(String owner, long accountId, Entry entry, ExchangeRates.Rate rate, String identity) {
        var id = bind(jdbc.sql("""
                INSERT INTO investment_transaction
                    (operation_date, type, instrument, units, unit_price, amount, currency, fee, account_id)
                SELECT :date, :type, :instrument, :units, :unitPrice, :amount, :currency, :fee, id
                FROM investment_account WHERE owner = :owner AND id = :accountId
                RETURNING id
                """), owner, accountId, entry).query(Long.class).optional();
        id.ifPresent(transaction -> {
            saveRate(transaction, rate);
            saveInstrumentType(transaction, entry.instrumentType());
            saveIdentity(owner, entry, identity);
        });
        return id;
    }

    @Transactional
    boolean update(String owner, long accountId, Entry entry, ExchangeRates.Rate rate, String identity) {
        boolean updated = bind(jdbc.sql("""
                UPDATE investment_transaction
                SET operation_date = :date, type = :type, instrument = :instrument, units = :units,
                    unit_price = :unitPrice, amount = :amount, currency = :currency, fee = :fee
                WHERE id = :id AND account_id = :accountId
                  AND EXISTS (SELECT 1 FROM investment_account WHERE id = :accountId AND owner = :owner)
                  AND NOT EXISTS (SELECT 1 FROM investment_trade_import WHERE transaction_id = :id)
                """), owner, accountId, entry).param("id", entry.id()).update() == 1;
        if (updated) {
            saveRate(entry.id(), rate);
            saveInstrumentType(entry.id(), entry.instrumentType());
            saveIdentity(owner, entry, identity);
        }
        return updated;
    }

    private void saveIdentity(String owner, Entry entry, String identity) {
        if (identity == null) return;
        String ticker = MoexQuotes.holdingKey(entry.instrument());
        var dated = new ExposureMappings.DatedTicker(ticker, LocalDate.parse(entry.date()));
        if (MoexQuotes.isIsin(identity)) mappings.recordAlias(owner, dated, identity);
        else if (ticker.equals(identity)) mappings.markAmbiguous(owner, dated);
    }

    private void saveInstrumentType(long id, String instrumentType) {
        jdbc.sql("""
                INSERT INTO investment_transaction_instrument_type VALUES (?, ?)
                ON CONFLICT(transaction_id) DO UPDATE SET instrument_type = excluded.instrument_type
                """).params(id, instrumentType).update();
    }

    private void saveRate(long id, ExchangeRates.Rate rate) {
        jdbc.sql("DELETE FROM investment_transaction_fx WHERE transaction_id = ?").param(id).update();
        if (rate != null && !rate.source().equals("RUB")) {
            jdbc.sql("INSERT INTO investment_transaction_fx VALUES (?, ?, ?, ?)")
                    .params(id, rate.rublesPerUnit().toPlainString(), rate.effectiveDate().toString(), rate.source()).update();
        }
    }

    ExchangeRates.Rate savedRate(Entry entry) {
        if (entry.currency().equals("RUB")) {
            return new ExchangeRates.Rate(BigDecimal.ONE, LocalDate.parse(entry.date()), "RUB");
        }
        return jdbc.sql("SELECT rate, effective_date, source FROM investment_transaction_fx WHERE transaction_id = ?")
                .param(entry.id()).query((rs, i) -> new ExchangeRates.Rate(new BigDecimal(rs.getString(1)),
                        LocalDate.parse(rs.getString(2)), rs.getString(3))).optional().orElse(null);
    }

    private static JdbcClient.StatementSpec bind(JdbcClient.StatementSpec statement, String owner,
                                                 long accountId, Entry entry) {
        return statement.params(entry.fields()).param("owner", owner).param("accountId", accountId);
    }
}
