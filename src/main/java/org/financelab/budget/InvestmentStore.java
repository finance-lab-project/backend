package org.financelab.budget;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import org.financelab.budget.InvestmentLedger.Payout;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
class InvestmentStore {
    enum AccountKind {
        INVESTMENT("ui.investment-account"),
        DEPOSIT("ui.deposit"),
        SAVINGS("ui.savings-account");

        private final String label;

        AccountKind(String label) {
            this.label = label;
        }

        public String label() {
            return InterfaceLanguage.text(label);
        }
    }

    record Figures(long closingValue, long creditedIncome) {}
    record AccountMonth(long id, String name, AccountKind kind, @Nullable Figures figures, @Nullable Long previousValue,
                        @Nullable Long value, @Nullable Payout payout, @Nullable String openingDate) {
        public BigDecimal income() { return payout == null ? null : payout.rubles(); }
        public boolean missingIncomeRate() { return payout != null && income() == null; }
    }

    private final JdbcClient jdbc;
    private final CurrencyBalances currencies;
    private final InvestmentLedger ledger;

    InvestmentStore(JdbcClient jdbc, CurrencyBalances currencies, InvestmentLedger ledger) {
        this.jdbc = jdbc;
        this.currencies = currencies;
        this.ledger = ledger;
    }

    List<AccountMonth> read(String owner, YearMonth month) {
        var income = ledger.income(owner, month, month);
        return jdbc.sql("""
                SELECT a.id, a.name, k.kind, m.period, m.closing_value, m.credited_income,
                       prior.closing_value AS previous_value, v.closing_value AS account_value, v.opening_date
                  FROM investment_account a CROSS JOIN (SELECT ? AS period) mth
                  LEFT JOIN savings_product k ON k.account_id = a.id
                  LEFT JOIN investment_month m ON m.account_id = a.id AND m.period = mth.period
                  LEFT JOIN investment_valuation v ON v.account_id = a.id AND v.period = mth.period
                  LEFT JOIN investment_valuation prior ON prior.account_id = a.id AND prior.period = ?
                 WHERE a.owner = ?
                 ORDER BY a.id
                """).params(month.toString(), month.minusMonths(1).toString(), owner)
                .query((rs, index) -> new AccountMonth(rs.getLong("id"), rs.getString("name"),
                        rs.getString("kind") == null ? AccountKind.INVESTMENT : AccountKind.valueOf(rs.getString("kind")),
                        rs.getString("period") == null ? null
                                : new Figures(rs.getLong("closing_value"), rs.getLong("credited_income")),
                        rs.getObject("previous_value") == null ? null : rs.getLong("previous_value"),
                        rs.getObject("account_value") == null ? null : rs.getLong("account_value"),
                        rs.getString("period") == null ? income.get(new InvestmentLedger.IncomeKey(rs.getLong("id"), month))
                                : new Payout(BigDecimal.valueOf(rs.getLong("credited_income"))), rs.getString("opening_date")))
                .list();
    }

    boolean addAccount(String owner, String name) {
        return jdbc.sql("""
                INSERT INTO investment_account (owner, name) VALUES (?, ?)
                ON CONFLICT (owner, name) DO NOTHING
                """).params(owner, name).update() == 1;
    }

    @Transactional
    boolean addAccount(String owner, String name, AccountKind kind) {
        if (!addAccount(owner, name)) return false;
        if (kind != AccountKind.INVESTMENT) {
            jdbc.sql("""
                    INSERT INTO savings_product (account_id, kind)
                    SELECT id, ? FROM investment_account WHERE owner = ? AND name = ?
                    """).params(kind.name(), owner, name).update();
        }
        return true;
    }

    @Transactional
    boolean saveMonth(String owner, long accountId, YearMonth month, Figures figures,
                      LocalDate valuationDate, List<ExchangeRates.Part> parts) {
        int updated = jdbc.sql("""
                INSERT INTO investment_month (account_id, period, closing_value, credited_income)
                SELECT id, ?, ?, ? FROM investment_account WHERE owner = ? AND id = ?
                ON CONFLICT (account_id, period) DO UPDATE SET
                    closing_value = excluded.closing_value, credited_income = excluded.credited_income
                """).params(month.toString(), figures.closingValue(), figures.creditedIncome(), owner, accountId)
                .update();
        if (updated == 0) return false;
        currencies.saveClosing(accountId, month, valuationDate, parts);
        return true;
    }

    @Transactional
    boolean saveMonth(String owner, long accountId, YearMonth month, Figures figures) {
        var saved = currencies.closing(accountId, month);
        return saveMonth(owner, accountId, month, figures, currencies.closingDate(month, saved), saved.parts());
    }
}
