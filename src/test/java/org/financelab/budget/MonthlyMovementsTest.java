package org.financelab.budget;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class MonthlyMovementsTest {
    private static final LocalDate DATE = LocalDate.of(2026, 11, 15);
    private static final YearMonth MONTH = YearMonth.from(DATE);

    @Test
    void bookedRatesAffectOnlyTheMeasuresThatUseTheTransaction() {
        var transfer = new InvestmentLedger.Entry(1, DATE.toString(), InvestmentLedger.Type.TRANSFER_IN,
                "", "", "", "30", "RUB", "");
        var interest = new InvestmentLedger.Entry(2, DATE.toString(), InvestmentLedger.Type.INTEREST,
                "", "", "", "10", "USD", "");
        var laterInterest = new InvestmentLedger.Entry(3, "2026-12-01", InvestmentLedger.Type.INTEREST,
                "", "", "", "500", "USD", "");
        var entries = List.of(transfer, interest, laterInterest);
        var rub = new ExchangeRates.Rate(BigDecimal.ONE, DATE, "RUB");
        var usd = new ExchangeRates.Rate(new BigDecimal("90"), DATE, "manual");
        var transferFx = new InvestmentLedger.Historical(rub, new BigDecimal("30"));
        var missingFx = new InvestmentLedger.Historical(null, null);
        var complete = InvestmentLedger.movements(entries, MONTH, Map.of(
                1L, transferFx, 2L, new InvestmentLedger.Historical(usd, new BigDecimal("900")), 3L, missingFx));
        assertThat(complete.rubles().net()).isEqualByComparingTo("930");
        assertThat(complete.rubles().payouts()).isEqualByComparingTo("900");
        assertThat(complete.rubles().transfers()).isEqualByComparingTo("30");

        var partial = InvestmentLedger.movements(entries, MONTH, Map.of(1L, transferFx, 2L, missingFx, 3L, missingFx));
        assertThat(partial.rubles().net()).isNull();
        assertThat(partial.rubles().payouts()).isNull();
        assertThat(partial.rubles().transfers()).isEqualByComparingTo("30");
        assertThat(partial.original()).isEqualTo(complete.original());
        assertThat(partial.original().get("USD").payouts()).isEqualByComparingTo("10");
    }
}
