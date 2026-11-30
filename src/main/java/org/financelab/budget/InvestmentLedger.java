package org.financelab.budget;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
class InvestmentLedger {
    enum Type {
        BUY("Покупка", true, false),
        SELL("Продажа", true, true),
        TRANSFER_IN("Пополнение", false, true),
        TRANSFER_OUT("Вывод", false, false),
        DIVIDEND("Дивиденды", false, true),
        COUPON("Купон", false, true),
        INTEREST("Проценты", false, true),
        TAX("Налог", false, false),
        COMMISSION("Комиссия", false, false);

        private final String label;
        private final boolean trade;
        private final boolean inflow;

        Type(String label, boolean trade, boolean inflow) {
            this.label = label;
            this.trade = trade;
            this.inflow = inflow;
        }

        public String label() { return label; }
        boolean trade() { return trade; }
        boolean transfer() { return this == TRANSFER_IN || this == TRANSFER_OUT; }
    }

    record Entry(long id, String date, Type type, String instrument, String units,
                 String unitPrice, String amount, String currency, String fee) {
        public Map<String, String> fields() {
            return Map.of("date", date, "type", type.name(), "instrument", instrument, "units", units,
                    "unitPrice", unitPrice, "amount", amount, "currency", currency, "fee", fee);
        }

        BigDecimal gross() {
            return type.trade() ? new BigDecimal(units).multiply(new BigDecimal(unitPrice)) : new BigDecimal(amount);
        }

        public String cashChange() {
            BigDecimal signed = type.inflow ? gross() : gross().negate();
            return signed.subtract(fee.isEmpty() ? BigDecimal.ZERO : new BigDecimal(fee))
                    .stripTrailingZeros().toPlainString();
        }
    }

    record Historical(ExchangeRates.Rate rate, BigDecimal total) {}

    record Opening(LocalDate date, long value) {}
    record IncomeKey(long accountId, YearMonth month) {}
    record Payout(BigDecimal rubles) {
        Payout plus(Payout other) {
            return new Payout(rubles == null || other.rubles == null ? null : rubles.add(other.rubles));
        }
    }

    private final JdbcClient jdbc;

    InvestmentLedger(JdbcClient jdbc) {
        this.jdbc = jdbc;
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

    List<Entry> read(String owner, long accountId) {
        return jdbc.sql("""
                SELECT t.* FROM investment_transaction t
                JOIN investment_account a ON a.id = t.account_id
                WHERE a.owner = ? AND a.id = ?
                ORDER BY t.operation_date DESC, t.id DESC
                """).params(owner, accountId)
                .query((rs, index) -> new Entry(rs.getLong("id"), rs.getString("operation_date"),
                        Type.valueOf(rs.getString("type")), rs.getString("instrument"), rs.getString("units"),
                        rs.getString("unit_price"), rs.getString("amount"), rs.getString("currency"),
                        rs.getString("fee"))).list();
    }

    @Transactional
    boolean add(String owner, long accountId, Entry entry, ExchangeRates.Rate rate) {
        var id = bind(jdbc.sql("""
                INSERT INTO investment_transaction
                    (operation_date, type, instrument, units, unit_price, amount, currency, fee, account_id)
                SELECT :date, :type, :instrument, :units, :unitPrice, :amount, :currency, :fee, id
                FROM investment_account WHERE owner = :owner AND id = :accountId
                RETURNING id
                """), owner, accountId, entry).query(Long.class).optional();
        id.ifPresent(transaction -> saveRate(transaction, rate));
        return id.isPresent();
    }

    @Transactional
    boolean update(String owner, long accountId, Entry entry, ExchangeRates.Rate rate) {
        boolean updated = bind(jdbc.sql("""
                UPDATE investment_transaction
                SET operation_date = :date, type = :type, instrument = :instrument, units = :units,
                    unit_price = :unitPrice, amount = :amount, currency = :currency, fee = :fee
                WHERE id = :id AND account_id = :accountId
                  AND EXISTS (SELECT 1 FROM investment_account WHERE id = :accountId AND owner = :owner)
                """), owner, accountId, entry).param("id", entry.id()).update() == 1;
        if (updated) saveRate(entry.id(), rate);
        return updated;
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
