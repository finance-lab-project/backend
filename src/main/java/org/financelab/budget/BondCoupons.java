package org.financelab.budget;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class BondCoupons {
    record Payment(String instrument, LocalDate paymentDate, LocalDate recordDate, BigDecimal perUnit,
                   String currency, String dayCount, BigDecimal settledUnits) {
        public String expected() {
            return settledUnits == null ? null : perUnit.multiply(settledUnits).stripTrailingZeros().toPlainString();
        }
    }

    private final JdbcClient jdbc;

    BondCoupons(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<Payment> forMonth(String owner, long account, YearMonth month) {
        return jdbc.sql("""
                SELECT s.* FROM bond_coupon_schedule s JOIN investment_account a ON a.id = s.account_id
                WHERE a.owner = ? AND a.id = ? AND payment_date BETWEEN ? AND ?
                ORDER BY payment_date, instrument
                """).params(owner, account, month.atDay(1).toString(), month.atEndOfMonth().toString())
                .query((rs, i) -> {
                    var units = rs.getString("settled_units");
                    return new Payment(rs.getString("instrument"), LocalDate.parse(rs.getString("payment_date")),
                        LocalDate.parse(rs.getString("record_date")), new BigDecimal(rs.getString("coupon_per_unit")),
                        rs.getString("currency"), rs.getString("day_count"), units == null ? null : new BigDecimal(units));
                }).list();
    }

    boolean save(String owner, long account, Payment p) {
        return jdbc.sql("""
                INSERT INTO bond_coupon_schedule
                    (account_id,instrument,payment_date,record_date,coupon_per_unit,currency,day_count,settled_units)
                SELECT id, ?, ?, ?, ?, ?, ?, nullif(?, '') FROM investment_account WHERE owner = ? AND id = ?
                ON CONFLICT(account_id,instrument,payment_date) DO UPDATE SET
                    record_date=excluded.record_date,coupon_per_unit=excluded.coupon_per_unit,
                    currency=excluded.currency,day_count=excluded.day_count,settled_units=excluded.settled_units
                """).params(p.instrument(), p.paymentDate().toString(), p.recordDate().toString(), p.perUnit().toPlainString(),
                        p.currency(), p.dayCount(), p.settledUnits() == null ? "" : p.settledUnits().toPlainString(),
                        owner, account).update() == 1;
    }
}
