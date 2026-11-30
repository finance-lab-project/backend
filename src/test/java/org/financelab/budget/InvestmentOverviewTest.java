package org.financelab.budget;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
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
        ledger = new InvestmentLedger(jdbc);
        overview = new InvestmentOverview(ledger, new MarketValuations(true, new StandardEnvironment(), null),
                new BudgetPeriod("2026-11"));
    }

    private List<InvestmentOverview.CurrencySummary> october(InvestmentLedger.Entry... entries) {
        for (var entry : entries) ledger.add("owner", 1, entry, null);
        return overview.forMonth("owner", null, YearMonth.of(2026, 10)).totals();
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
