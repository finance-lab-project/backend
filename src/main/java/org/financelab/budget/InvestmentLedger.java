package org.financelab.budget;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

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

        public String cashChange() {
            BigDecimal gross = type.trade()
                    ? new BigDecimal(units).multiply(new BigDecimal(unitPrice))
                    : new BigDecimal(amount);
            BigDecimal signed = type.inflow ? gross : gross.negate();
            return signed.subtract(fee.isEmpty() ? BigDecimal.ZERO : new BigDecimal(fee))
                    .stripTrailingZeros().toPlainString();
        }
    }

    record Opening(LocalDate date, long value) {}
    record IncomeKey(long accountId, YearMonth month) {}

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

    Map<IncomeKey, BigInteger> income(String owner, YearMonth first, YearMonth last) {
        var totals = new HashMap<IncomeKey, BigDecimal>();
        jdbc.sql("""
                SELECT t.account_id, t.operation_date, t.amount
                  FROM investment_transaction t
                  JOIN investment_account a ON a.id = t.account_id
                  LEFT JOIN investment_opening o ON o.account_id = a.id
                 WHERE a.owner = ? AND t.operation_date BETWEEN ? AND ?
                   AND (o.position_date IS NULL OR t.operation_date > o.position_date)
                   AND t.currency = 'RUB' AND t.type IN ('DIVIDEND', 'COUPON', 'INTEREST')
                """).params(owner, first.atDay(1).toString(), last.atEndOfMonth().toString())
                .query(rs -> {
                    var key = new IncomeKey(rs.getLong(1), YearMonth.parse(rs.getString(2).substring(0, 7)));
                    totals.merge(key, new BigDecimal(rs.getString(3)), BigDecimal::add);
                });
        var result = new HashMap<IncomeKey, BigInteger>();
        totals.forEach((key, amount) -> result.put(key, amount.setScale(0, RoundingMode.HALF_UP).toBigIntegerExact()));
        return result;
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

    boolean add(String owner, long accountId, Entry entry) {
        return bind(jdbc.sql("""
                INSERT INTO investment_transaction
                    (operation_date, type, instrument, units, unit_price, amount, currency, fee, account_id)
                SELECT :date, :type, :instrument, :units, :unitPrice, :amount, :currency, :fee, id
                FROM investment_account WHERE owner = :owner AND id = :accountId
                """), owner, accountId, entry).update() == 1;
    }

    boolean update(String owner, long accountId, Entry entry) {
        return bind(jdbc.sql("""
                UPDATE investment_transaction
                SET operation_date = :date, type = :type, instrument = :instrument, units = :units,
                    unit_price = :unitPrice, amount = :amount, currency = :currency, fee = :fee
                WHERE id = :id AND account_id = :accountId
                  AND EXISTS (SELECT 1 FROM investment_account WHERE id = :accountId AND owner = :owner)
                """), owner, accountId, entry).param("id", entry.id()).update() == 1;
    }

    private static JdbcClient.StatementSpec bind(JdbcClient.StatementSpec statement, String owner,
                                                 long accountId, Entry entry) {
        return statement.params(entry.fields()).param("owner", owner).param("accountId", accountId);
    }
}
