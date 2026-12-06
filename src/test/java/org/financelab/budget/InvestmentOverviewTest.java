package org.financelab.budget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class InvestmentOverviewTest {
    @TempDir Path directory;
    private InvestmentLedger ledger;
    private InvestmentOverview overview;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("overview.sqlite"));
        new ResourceDatabasePopulator(new ClassPathResource("sql/init/schema.sql")).execute(dataSource);
        var jdbc = JdbcClient.create(dataSource);
        jdbc.sql("INSERT INTO investment_account(id, owner, name) VALUES (1, 'owner', 'First')").update();
        ledger = new InvestmentLedger(jdbc, new ExposureMappings(jdbc));
        overview = new InvestmentOverview(ledger, new MarketValuations(true, new StandardEnvironment(), null),
                new BudgetPeriod("2026-11"));
    }

    private List<InvestmentOverview.CurrencySummary> october(InvestmentLedger.Entry... entries) {
        for (var entry : entries) ledger.add("owner", 1, entry, null);
        return overview.forMonth("owner", null, YearMonth.of(2026, 10)).totals();
    }

    @Test
    void aDepositAfterTotalLossPreservesDrawdownAndOriginalPeak() {
        var date = YearMonth.of(2026, 10);
        october(new InvestmentLedger.Entry(0, "2026-10-01", InvestmentLedger.Type.TRANSFER_IN,
                        "", "", "", "100", "RUB", ""),
                new InvestmentLedger.Entry(0, "2026-10-02", InvestmentLedger.Type.COMMISSION,
                        "", "", "", "100", "RUB", ""));
        var before = overview.forMonth("owner", 1L, date).performance().get("RUB");
        assertEquals("−100", before.drawdown());
        assertEquals("−100", before.profit());
        assertEquals(LocalDate.of(2026, 10, 1), before.peakDate());

        ledger.add("owner", 1, new InvestmentLedger.Entry(0, "2026-10-03", InvestmentLedger.Type.TRANSFER_IN,
                "", "", "", "100", "RUB", ""), null);
        var after = overview.forMonth("owner", 1L, date).performance().get("RUB");
        assertEquals("200", after.netInvested());
        assertEquals(before.drawdown(), after.drawdown());
        assertEquals(before.profit(), after.profit());
        assertEquals(before.peakDate(), after.peakDate());
        assertFalse(after.incomplete());
    }

    @Test
    void recoveringToTheSameValueKeepsTheFirstPeakUntilAGenuineNewHigh() {
        october(new InvestmentLedger.Entry(0, "2026-10-01", InvestmentLedger.Type.TRANSFER_IN,
                        "", "", "", "75", "RUB", ""),
                new InvestmentLedger.Entry(0, "2026-10-02", InvestmentLedger.Type.COMMISSION,
                        "", "", "", "1", "RUB", ""),
                new InvestmentLedger.Entry(0, "2026-10-03", InvestmentLedger.Type.INTEREST,
                        "", "", "", "1", "RUB", ""));
        var month = YearMonth.of(2026, 10);
        var recovery = overview.forMonth("owner", 1L, month).performance().get("RUB");
        assertEquals("0", recovery.drawdown());
        assertEquals(LocalDate.of(2026, 10, 1), recovery.peakDate());

        ledger.add("owner", 1, new InvestmentLedger.Entry(0, "2026-10-04", InvestmentLedger.Type.INTEREST,
                "", "", "", "0.01", "RUB", ""), null);
        var newHigh = overview.forMonth("owner", 1L, month).performance().get("RUB");
        assertEquals("0", newHigh.drawdown());
        assertEquals(LocalDate.of(2026, 10, 4), newHigh.peakDate());
    }

    @Test
    void firstReliableCloseSetsPeakAfterSameDayFees() {
        var totals = october(
                new InvestmentLedger.Entry(0, "2026-10-01", InvestmentLedger.Type.TRANSFER_IN,
                        "", "", "", "100", "RUB", ""),
                new InvestmentLedger.Entry(0, "2026-10-01", InvestmentLedger.Type.COMMISSION,
                        "", "", "", "10", "RUB", ""));
        var performance = overview.forMonth("owner", 1L, YearMonth.of(2026, 10)).performance().get("RUB");

        assertEquals("90", totals.get(0).value());
        assertEquals("−10", performance.profit());
        assertEquals("0", performance.drawdown());
        assertEquals(LocalDate.of(2026, 10, 1), performance.peakDate());
    }

    @Test
    void aKnownNegativeValuationKeepsLifetimeProfitWhenDrawdownIsUnavailable() {
        var totals = october(
                new InvestmentLedger.Entry(0, "2026-10-01", InvestmentLedger.Type.TRANSFER_IN,
                        "", "", "", "100", "RUB", ""),
                new InvestmentLedger.Entry(0, "2026-10-02", InvestmentLedger.Type.COMMISSION,
                        "", "", "", "150", "RUB", ""));
        var performance = overview.forMonth("owner", 1L, YearMonth.of(2026, 10)).performance().get("RUB");

        assertEquals("-50", totals.get(0).value());
        assertEquals("100", performance.netInvested());
        assertEquals("−150", performance.profit());
        assertNull(performance.drawdown());
    }

    @Test
    void missingRubQuoteLeavesUsdTotalsAvailable() {
        var totals = october(
                new InvestmentLedger.Entry(1, "2026-10-01", InvestmentLedger.Type.TRANSFER_IN,
                        "", "", "", "250", "USD", ""),
                new InvestmentLedger.Entry(2, "2026-10-02", InvestmentLedger.Type.BUY,
                        "UNQUOTED", "1", "25", "", "RUB", ""));

        assertEquals(new InvestmentOverview.CurrencySummary("USD", "250", "250", "250", "0", "250", "0", "250", "0"),
                totals.get(1));
        assertEquals(new InvestmentOverview.CurrencySummary("RUB", null, "-25", "0", "0", "0",
                "0", null, null), totals.get(0));
    }

    @Test
    void missingOpeningQuoteOnlyBlocksChangeAndProfitForItsCurrency() {
        var totals = october(
                new InvestmentLedger.Entry(1, "2026-09-30", InvestmentLedger.Type.BUY,
                        "UNQUOTED", "1", "25", "", "RUB", ""),
                new InvestmentLedger.Entry(2, "2026-10-01", InvestmentLedger.Type.SELL,
                        "UNQUOTED", "1", "30", "", "RUB", ""),
                new InvestmentLedger.Entry(3, "2026-10-01", InvestmentLedger.Type.TRANSFER_IN,
                        "", "", "", "250", "USD", ""));

        assertEquals(new InvestmentOverview.CurrencySummary("USD", "250", "250", "250", "0", "250", "0", "250", "0"),
                totals.get(1));
        assertEquals(new InvestmentOverview.CurrencySummary("RUB", "5", "5", "0", "0", "0", "0",
                null, null), totals.get(0));
    }

    @Test
    void closingAnUnquotedPositionInAnotherCurrencyLeavesBothProfitsUnavailable() {
        var sellDay = LocalDate.of(2026, 10, 3);
        var totals = october(
                new InvestmentLedger.Entry(0, "2026-10-01", InvestmentLedger.Type.TRANSFER_IN,
                        "", "", "", "100", "RUB", ""),
                new InvestmentLedger.Entry(0, "2026-10-02", InvestmentLedger.Type.BUY,
                        "UNQUOTED", "1", "25", "", "RUB", ""),
                new InvestmentLedger.Entry(0, sellDay.toString(), InvestmentLedger.Type.SELL,
                        "UNQUOTED", "1", "30", "", "USD", ""));
        var snapshot = overview.forMonth("owner", 1L, YearMonth.of(2026, 10));

        assertEquals(List.of(), snapshot.holdings());
        assertEquals(List.of("RUB", "USD"), totals.stream().map(InvestmentOverview.CurrencySummary::currency).toList());
        assertEquals(List.of("75", "30"), totals.stream().map(InvestmentOverview.CurrencySummary::value).toList());
        for (var total : totals) {
            var performance = snapshot.performance().get(total.currency());
            assertEquals(sellDay, performance.lastCurrencyMismatch());
            assertNull(total.profit());
            assertNull(performance.profit());
        }
    }

    @Test
    void anOpenPositionChangingQuoteCurrencyDoesNotCreatePerformance() {
        var buyDay = LocalDate.of(2026, 10, 29);
        var switchDay = buyDay.plusDays(1);
        var quotes = new TreeMap<LocalDate, MarketValuations.Quote>();
        quotes.put(buyDay, new MarketValuations.Quote("SWITCH", buyDay, "TEST", "RUB", new BigDecimal("100"), null, null));
        quotes.put(switchDay, new MarketValuations.Quote("SWITCH", switchDay, "TEST", "USD", BigDecimal.ONE, null, null));
        var moex = mock(MoexQuotes.class);
        when(moex.history(eq("SWITCH"), any(), any())).thenReturn(quotes);
        when(moex.latest(eq("SWITCH"), any())).thenAnswer(call -> quotes.floorEntry(call.getArgument(1)).getValue());
        overview = new InvestmentOverview(ledger, new MarketValuations(false, new StandardEnvironment(), moex),
                new BudgetPeriod("2026-11"));
        var totals = october(
                new InvestmentLedger.Entry(0, "2026-10-28", InvestmentLedger.Type.TRANSFER_IN,
                        "", "", "", "100", "RUB", ""),
                new InvestmentLedger.Entry(0, buyDay.toString(), InvestmentLedger.Type.BUY,
                        "SWITCH", "1", "100", "", "RUB", ""));
        assertEquals("0", totals.get(0).value());
        assertEquals("1", totals.get(1).value());
        var snapshot = overview.forMonth("owner", 1L, YearMonth.of(2026, 10));
        for (var total : totals) {
            var row = snapshot.performance().get(total.currency());
            assertEquals(switchDay, row.lastCurrencyMismatch());
            assertNull(total.profit());
            assertNull(row.profit());
            assertNull(row.drawdown());
        }
    }

    @Test
    void aDatedZeroOpeningSuppliesAKnownPerformanceBaseline() {
        ledger.saveOpening("owner", 1, new InvestmentLedger.Opening(LocalDate.of(2026, 11, 23), 0));
        ledger.add("owner", 1, new InvestmentLedger.Entry(0, "2026-11-24", InvestmentLedger.Type.TRANSFER_IN,
                "", "", "", "100000", "RUB", ""), null);
        ledger.add("owner", 1, new InvestmentLedger.Entry(0, "2026-11-26", InvestmentLedger.Type.BUY,
                "DRAWDEMO", "1000", "100", "", "RUB", ""), null);
        var month = YearMonth.of(2026, 11);
        var performance = overview.forMonth("owner", 1L, month).performance().get("RUB");
        assertEquals("100000", performance.netInvested());
        assertEquals("+8000", performance.profit());
        assertEquals("−10", performance.drawdown());
        assertEquals(LocalDate.of(2026, 11, 26), performance.peakDate());
        assertFalse(performance.incomplete());
        assertEquals(performance, overview.forMonth("owner", null, month).performance().get("RUB"));
    }

    @Test
    void datedOpeningExcludesEarlierTransactionsAndKeepsUnknownHoldingsOutOfTotals() {
        ledger.saveOpening("owner", 1, new InvestmentLedger.Opening(LocalDate.of(2026, 10, 15), 10000));
        var totals = october(
                new InvestmentLedger.Entry(0, "2026-10-14", InvestmentLedger.Type.INTEREST,
                        "", "", "", "400", "RUB", ""),
                new InvestmentLedger.Entry(0, "2026-10-15", InvestmentLedger.Type.COUPON,
                        "", "", "", "500", "RUB", ""),
                new InvestmentLedger.Entry(0, "2026-10-16", InvestmentLedger.Type.COUPON,
                        "", "", "", "300", "RUB", ""));

        assertEquals(List.of(new InvestmentOverview.CurrencySummary("RUB", null,
                null, "0", "0", "0", "300", null, null)), totals);
        assertEquals(totals, overview.forMonth("owner", 1L, YearMonth.of(2026, 10)).totals());
        assertEquals(3, ledger.read("owner", 1).size());
        assertEquals(List.of(), overview.forMonth("other-owner", 1L, YearMonth.of(2026, 10)).totals());
    }
}
