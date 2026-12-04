package org.financelab.budget;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.List;
import org.financelab.budget.InvestmentLedger.Payout;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
class FireStore {
    record Account(long id, String name, boolean selected, @Nullable YearMonth month, @Nullable Long balance,
                   @Nullable String openingDate) {}
    record AccountIncome(YearMonth month, String name, @Nullable Payout payout, boolean complete) {
        BigDecimal credited() { return payout == null ? null : payout.rubles(); }
        boolean missingRate() { return payout != null && credited() == null; }
    }

    private final JdbcClient jdbc;
    private final InvestmentLedger ledger;

    FireStore(JdbcClient jdbc, InvestmentLedger ledger) {
        this.jdbc = jdbc;
        this.ledger = ledger;
    }

    Long goal(String owner, String kind) {
        return jdbc.sql("SELECT amount FROM fire_goal WHERE owner = ? AND kind = ?")
                .params(owner, kind).query(Long.class).optional().orElse(null);
    }

    void saveGoal(String owner, String kind, long amount) {
        jdbc.sql("""
                INSERT INTO fire_goal (owner, kind, amount) VALUES (?, ?, ?)
                ON CONFLICT (owner, kind) DO UPDATE SET amount = excluded.amount
                """).params(owner, kind, amount).update();
    }

    List<Account> accounts(String owner) {
        return jdbc.sql("""
                WITH selected AS (
                    SELECT a.id FROM investment_account a JOIN fire_account f ON f.account_id = a.id
                     WHERE a.owner = :owner
                ), observation AS (
                    SELECT MAX(m.period) AS period FROM investment_valuation m JOIN selected s ON s.id = m.account_id
                )
                SELECT a.id, a.name, s.id IS NOT NULL AS selected, o.period, m.closing_value, m.opening_date
                  FROM investment_account a CROSS JOIN observation o
                  LEFT JOIN selected s ON s.id = a.id
                  LEFT JOIN investment_valuation m ON m.account_id = s.id AND m.period = o.period
                 WHERE a.owner = :owner
                 ORDER BY a.id
                """).param("owner", owner).query((rs, index) -> {
                    String month = rs.getString("period");
                    Long balance = rs.getObject("closing_value") == null ? null : rs.getLong("closing_value");
                    return new Account(rs.getLong("id"), rs.getString("name"), rs.getBoolean("selected"),
                            month == null ? null : YearMonth.parse(month), balance, rs.getString("opening_date"));
                }).list();
    }

    List<AccountIncome> incomeHistory(String owner, YearMonth last) {
        YearMonth first = last.minusMonths(11);
        var ledgerIncome = ledger.income(owner, first, last);
        var rows = jdbc.sql("""
                WITH RECURSIVE months(period) AS (
                    SELECT :first
                    UNION ALL
                    SELECT strftime('%Y-%m', period || '-01', '+1 month') FROM months WHERE period < :last
                )
                SELECT months.period, a.name, a.id, m.credited_income
                  FROM months CROSS JOIN investment_account a
                  JOIN fire_account f ON f.account_id = a.id
                  LEFT JOIN investment_month m ON m.account_id = a.id AND m.period = months.period
                 WHERE a.owner = :owner
                 ORDER BY months.period, a.id
                """).param("owner", owner).param("first", first.toString()).param("last", last.toString())
                .query((rs, index) -> {
                    var month = YearMonth.parse(rs.getString("period"));
                    String name = rs.getString("name");
                    if (rs.getObject("credited_income") != null) {
                        return new AccountIncome(month, name, new Payout(BigDecimal.valueOf(rs.getLong("credited_income"))), true);
                    }
                    var credited = ledgerIncome.get(new InvestmentLedger.IncomeKey(rs.getLong("id"), month));
                    // Individual payouts establish credited income. A monthly snapshot confirms completeness.
                    return new AccountIncome(month, name, credited, false);
                }).list();
        // Older snapshots still establish that the account was observed before this window.
        var oldest = jdbc.sql("""
                SELECT MIN(m.period) FROM investment_month m
                JOIN fire_account f ON f.account_id = m.account_id
                JOIN investment_account a ON a.id = m.account_id
                WHERE a.owner = ?
                HAVING COUNT(*) > 0
                """).param(owner).query(String.class).optional().map(YearMonth::parse).orElse(last.plusMonths(1));
        var start = rows.stream().filter(row -> row.payout() != null && row.month().isBefore(oldest))
                .findFirst().map(AccountIncome::month).orElse(oldest);
        return rows.stream().dropWhile(row -> row.month().isBefore(start)).toList();
    }

    @Transactional
    void saveAccounts(String owner, List<Long> accountIds) {
        jdbc.sql("""
                DELETE FROM fire_account WHERE account_id IN (SELECT id FROM investment_account WHERE owner = ?)
                """).param(owner).update();
        for (long id : accountIds.stream().distinct().toList()) {
            int inserted = jdbc.sql("""
                    INSERT INTO fire_account (account_id) SELECT id FROM investment_account WHERE owner = ? AND id = ?
                    """).params(owner, id).update();
            if (inserted == 0) throw new IllegalArgumentException(InterfaceLanguage.text("ui.select-accounts-from-the-list"));
        }
    }
}
