package org.financelab.budget;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.financelab.budget.InvestmentLedger.Entry;
import org.financelab.budget.InvestmentLedger.Type;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.context.ConfigurableApplicationContext;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CapitalAllocationTest {
    @TempDir Path directory;

    private final String owner = "owner-a", isin = "XX0000000033";
    private final LocalDate tradeDate = LocalDate.parse("2026-11-25");
    private final LocalDate seven = LocalDate.parse("2026-12-04");
    private final MoexQuotes moex = mock(MoexQuotes.class);
    private ConfigurableApplicationContext app;
    private MockMvc mvc;
    private FireStore store;
    private StockRefreshes refreshes;
    private InvestmentLedger ledger;
    private ExposureMappings exposures;
    private CapitalAllocation allocation, live;
    private MarketValuations liveMarkets;
    private ExchangeRates rates;

    @BeforeEach
    void openPortfolio() {
        app = new SpringApplicationBuilder(FinanceLabApplication.class).profiles("fixture")
                .contextFactory(t -> new GenericWebApplicationContext(new MockServletContext()))
                .run("--spring.datasource.url=jdbc:sqlite:" + directory.resolve("risk.sqlite"), "--budget.current-month=2026-12",
                        "--budget.instrument-catalogue.synthetic=true", "--budget.owner-a-password=fixture-owner-a",
                        "--budget.owner-b-password=fixture-owner-b", "--logging.level.root=WARN");
        mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app).build();
        store = app.getBean(FireStore.class);
        ledger = app.getBean(InvestmentLedger.class);
        allocation = app.getBean(CapitalAllocation.class);
        exposures = app.getBean(ExposureMappings.class);
        rates = app.getBean(ExchangeRates.class);
        liveMarkets = new MarketValuations(false, new MockEnvironment(), moex);
        refreshes = new StockRefreshes(app.getBean(JdbcClient.class), liveMarkets, app.getBean(JsonMapper.class),
                exposures, app.getBean(TransactionTemplate.class));
        live = new CapitalAllocation(ledger, liveMarkets, rates, exposures, app.getBean(StockRefreshes.class));
    }

    @AfterEach
    void closePortfolio() {
        app.close();
    }

    @Test
    void dividendOnlyHistoryLeavesReportedCapitalOutsideRiskWeights() throws Exception {
        var account = addAccount("Dividend-only portfolio");
        store.saveAccounts(owner, List.of(account.id()));
        var date = LocalDate.parse("2026-11-30");
        app.getBean(InvestmentStore.class).saveMonth(owner, account.id(), java.time.YearMonth.from(date),
                new InvestmentStore.Figures(9000, 10));
        ledger.add(owner, account.id(), new Entry(0, "2026-11-05", Type.DIVIDEND, isin, "", "", "10", "RUB", "0"), null);

        var report = allocation.at(owner, List.of(account), date);
        assertTotals(report, "10", "10");
        for (var breakdown : List.of(report.ownership(), report.lookThrough())) {
            assertThat(breakdown.keySet()).containsExactly("cash");
            assertThat(breakdown.get("cash")).isEqualByComparingTo("10");
        }
        assertThat(report.percent(report.ownership().get("cash"))).isEqualByComparingTo("100");
        assertThat(report.incompleteAccounts()).containsExactly(account.name());
        var response = mvc.perform(get("/fire/allocation").principal(() -> owner).param("date", date.toString()))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(Jsoup.parse(response.getContentAsString(StandardCharsets.UTF_8)).select("#capital-map").text())
                .contains("Неполная история операций по счетам: " + account.name());
    }

    @Test
    void selectedCapitalReconcilesAcrossDatedViewsAndPrivateMappings() throws Exception {
        long id = addAccount("Test portfolio").id();
        store.saveAccounts(owner, List.of(id));
        var accounts = store.accounts(owner);
        transfer(id, "2026-11-25", Type.TRANSFER_IN, "100");
        mvc.perform(post("/investments/2026-11/accounts/" + id + "/ledger").principal(() -> owner)
                .param("date", "2026-11-25").param("type", "BUY").param("instrument", isin)
                .param("units", "0.5").param("unitPrice", "40").param("currency", "RUB")
                .param("instrumentType", "fund")).andExpect(status().is3xxRedirection());
        trade(id, "2026-11-25", Type.BUY, "DEMOF", "0.5", "40", "fund");
        when(moex.stableInstrumentId("DEMOF", tradeDate)).thenReturn(isin);

        var unquoted = live.at(owner, accounts, seven);
        verify(moex).latest(eq(isin), eq(seven), any());
        var unquotedFund = holding(unquoted, isin);
        assertThat(unquotedFund.direct()).isEqualTo("fund");
        assertThat(unquotedFund.value()).isNull();

        mvc.perform(disclosure(owner, isin, "2026-12-01", "Synthetic fund disclosure")
                .param("classes", "equity=75\nbond=25").param("currencies", "USD=60\nEUR=25")
                .param("factors", "Energy=60")).andExpect(status().is3xxRedirection());
        var mapped = allocation.at(owner, accounts, seven);
        var fund = holding(mapped, isin);
        assertThat(fund.rubles()).isEqualByComparingTo("40");
        assertThat(fund.mapping().instrument()).isEqualTo(isin);
        assertThat(fund.mapping().effective()).isEqualTo(LocalDate.parse("2026-12-01"));

        // Reopen with no provider response after viewing the report, without refreshing the ledger.
        when(moex.stableInstrumentId("DEMOF", tradeDate)).thenReturn(null);
        var offline = live.at(owner, accounts, seven);
        assertTotals(offline, "100", "100");
        assertThat(holding(offline, isin).mapping().source()).isEqualTo("Synthetic fund disclosure");
        var aged = live.at(owner, accounts, seven.plusDays(1));
        assertTotals(aged, "100", "60");
        assertThat(holding(aged, isin).tradeDate()).isEqualTo("2026-11-27");
        assertBreakdown(mapped.ownership(), Map.of("cash", "60", "fund", "40"));
        assertBreakdown(mapped.lookThrough(), Map.of("cash", "60", "equity", "30", "bond", "10"));
        assertBreakdown(mapped.currencies(), Map.of("RUB", "60", "USD", "24", "EUR", "10", "unknown", "6"));
        assertBreakdown(mapped.factors(), Map.of("Energy", "24", "unknown", "76"));
        assertThat(allocation.at(owner, accounts, LocalDate.parse("2026-11-30")).lookThrough().get("unknown"))
                .isEqualByComparingTo("40");

        var page = renderReport();
        assertThat(page.text()).contains("Synthetic fund disclosure", "Energy");
        assertThat(page.select("form textarea[name=classes]").text()).contains("equity=75");
        mvc.perform(disclosure("owner-b", isin, "2026-12-01", "Other owner")
                .param("classes", "").param("factors", "")).andExpect(status().isNotFound());
        mvc.perform(disclosure(owner, isin, "2026-12-03", "Later disclosure")
                .param("classes", "equity=50").param("currencies", "USD=25").param("factors", "Energy=50"))
                .andExpect(status().is3xxRedirection());
        var earlier = allocation.at(owner, accounts, seven.minusDays(2));
        assertThat(earlier.currencies().get("USD")).isEqualByComparingTo("24");
        var later = allocation.at(owner, accounts, seven.minusDays(1));
        assertBreakdown(later.ownership(), Map.of("cash", "60", "fund", "40"));
        assertBreakdown(later.lookThrough(), Map.of("cash", "60", "equity", "20", "unknown", "20"));
        assertBreakdown(later.currencies(), Map.of("RUB", "60", "USD", "10", "unknown", "30"));
        assertBreakdown(later.factors(), Map.of("Energy", "20", "unknown", "80"));
        var investments = app.getBean(InvestmentStore.class);
        var november = java.time.YearMonth.of(2026, 11);
        investments.saveMonth(owner, id, november, new InvestmentStore.Figures(8000, 0));
        var separate = allocation.at(owner, accounts, seven);
        assertThat(separate.incompleteAccounts()).isEmpty();
        assertThat(separate.valued()).isEqualByComparingTo("100");
        // A saved valuation date, including one in the same month, sets the order of the evidence.
        investments.saveMonth(owner, id, november, new InvestmentStore.Figures(8000, 0),
                LocalDate.of(2026, 11, 20), List.of());
        assertThat(allocation.at(owner, accounts, seven).incompleteAccounts()).containsExactly("Test portfolio");
        investments.saveMonth(owner, id, november, new InvestmentStore.Figures(0, 0),
                LocalDate.of(2026, 11, 20), List.of());
        assertThat(allocation.at(owner, accounts, seven).incompleteAccounts()).isEmpty();
        investments.saveMonth(owner, id, november.minusMonths(1),
                new InvestmentStore.Figures(9000, 0));
        var withReportedBalance = allocation.at(owner, accounts, seven);
        assertThat(withReportedBalance.incompleteAccounts()).containsExactly("Test portfolio");
        assertTotals(withReportedBalance, "100", "100");
        assertBreakdown(withReportedBalance.ownership(), Map.of("cash", "60", "fund", "40"));
        assertThat(ledger.latestSnapshot(owner, id, november.minusMonths(1)).orElseThrow().closingValue())
                .isEqualTo(9000);

        var opening = new InvestmentLedger.Opening(LocalDate.of(2026, 11, 1), 9000);
        ledger.saveOpening(owner, id, opening);
        var partial = allocation.at(owner, accounts, seven);
        assertThat(partial.incompleteAccounts()).containsExactly("Test portfolio");
        assertBreakdown(partial.ownership(), Map.of("cash", "60", "fund", "40"));
        assertTotals(partial, "100", "100");
        assertThat(ledger.opening(owner, id)).contains(opening);

        // Conflicting identities invalidate the ticker mapping.
        when(moex.stableInstrumentId("DEMOF", tradeDate)).thenReturn("XX0000000025");
        var conflicting = live.at(owner, accounts, seven);
        assertThat(holding(conflicting, "DEMOF").mapping()).isNull();
        assertThat(exposures.aliases("owner-b")).isEmpty();
        var other = addAccount("Ambiguous trade");
        mvc.perform(post("/investments/2026-11/accounts/" + other.id() + "/ledger").principal(() -> owner)
                .param("date", "2026-11-25").param("type", "BUY").param("instrument", "DEMO")
                .param("units", "1").param("unitPrice", "1").param("currency", "RUB"))
                .andExpect(status().is3xxRedirection());
        assertThat(exposures.aliases(owner)).containsEntry(
                new ExposureMappings.DatedTicker("DEMO", tradeDate), ExposureMappings.UNRESOLVED);
        mvc.perform(disclosure(owner, "DEMOF", "2026-12-01", "Ambiguous disclosure")
                .param("classes", "equity=100").param("factors", "Energy=100"))
                .andExpect(status().is(422));
        assertThat(exposures.at(owner, seven)).doesNotContainKey("DEMOF");
        legacyDisclosure("DEMOF", LocalDate.parse("2026-12-01"));
        when(moex.latest(eq("DEMOF"), eq(seven), any())).thenReturn(quote("XX0000000025", seven, "RUB", 4000));
        stubClose(isin, seven, seven, "RUB", 40);
        var ambiguous = live.at(owner, accounts, seven);
        assertTotals(ambiguous, "80", "80");
        assertThat(ambiguous.unpriced()).isOne();
        assertThat(ambiguous.ownership().get("cash")).isEqualByComparingTo("60");
        assertThat(ambiguous.ownership().get("fund")).isEqualByComparingTo("20");
        assertThat(holding(ambiguous, isin).rubles()).isEqualByComparingTo("20");
        verify(moex, never()).latest(eq("DEMOF"), eq(seven), any());
        var ambiguousFund = holding(ambiguous, "DEMOF");
        assertThat(ambiguousFund.value()).isNull();
        assertThat(ambiguousFund.rubles()).isNull();
        assertThat(ambiguousFund.eligible()).isFalse();
        assertThat(ambiguousFund.mapping()).isNull();
        var ambiguousPage = renderReport();
        assertThat(ambiguousPage.select("form input[name=instrument][value=DEMOF]")).isEmpty();
        assertThat(ambiguousPage.text()).doesNotContain("Legacy ticker disclosure");
    }

    @Test
    void retainedManualCloseValuesCurrentUnitsDuringProviderOutage() {
        var account = addAccount("Retained quote portfolio");
        long id = account.id();
        var accounts = List.of(account);
        var closeDate = seven.minusDays(7);
        var refreshTime = Instant.parse("2026-12-04T20:59:30Z");
        var clock = Clock.fixed(refreshTime, ZoneOffset.UTC);
        var unavailable = new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        transfer(id, tradeDate.toString(), Type.TRANSFER_IN, "140");
        trade(id, tradeDate.toString(), Type.BUY, "DEMOF", "2", "40", "fund");
        when(moex.stableInstrumentId("DEMOF", tradeDate)).thenReturn(isin);
        when(moex.latest("DEMOF", seven)).thenReturn(quote(isin, closeDate, "RUB", 40));
        var saved = refresh(id, clock);
        // A panel price alone does not verify the instrument.
        assertThat(refreshes.retainedQuotes(id, seven)).isEmpty();
        stubClose(isin, seven, closeDate, "RUB", 40);
        when(moex.latest("DEMOF", seven)).thenReturn(null);
        assertThatThrownBy(() -> refresh(id, clock)).isInstanceOf(ResponseStatusException.class);
        assertThat(saved.succeededAt()).isEqualTo(refreshTime.toString());
        assertThat(saved.positions()).contains("\"value\":\"80\"");

        trade(id, "2026-11-26", Type.SELL, isin, "1", "40", "fund");
        transfer(id, "2026-11-26", Type.TRANSFER_OUT, "40");
        when(moex.stableInstrumentId("DEMOF", tradeDate)).thenReturn(null);
        when(moex.latest(isin, seven)).thenThrow(unavailable);
        when(moex.latest(eq(isin), any(LocalDate.class), any()))
                .thenThrow(unavailable);
        assertThatThrownBy(() -> refresh(id, clock))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(live.at(owner, accounts, closeDate.minusDays(1)).unpriced()).isOne();

        var eligible = live.at(owner, accounts, seven);
        assertTotals(eligible, "100", "100");
        assertThat(eligible.unpriced()).isZero();
        assertBreakdown(eligible.ownership(), Map.of("cash", "60", "fund", "40"));

        var stale = live.at(owner, accounts, seven.plusDays(1));
        assertTotals(stale, "100", "60");
        assertThat(stale.unpriced()).isZero();
        assertThat(stale.excluded()).isOne();
        assertThat(stale.ownership()).containsOnlyKeys("cash");
        assertThat(holding(stale, isin).tradeDate()).isEqualTo(closeDate.toString());
        assertThat(holding(stale, isin).rubles()).isEqualByComparingTo("40");
        assertThat(refreshes.saved(id)).isEqualTo(new StockRefreshes.Saved(saved.succeededAt(), saved.positions(), true));

        stubClose(isin, seven, closeDate.minusDays(1), "RUB", 1);
        assertThat(live.at(owner, accounts, seven).covered()).isEqualByComparingTo("100");
        stubClose(isin, seven, closeDate.plusDays(1), "RUB", 45);
        assertThat(live.at(owner, accounts, seven).covered()).isEqualByComparingTo("105");

        var nextDay = seven.plusDays(1);
        var newer = quote(isin, nextDay, "RUB", 50);
        when(moex.latest(isin, nextDay)).thenReturn(newer);
        doReturn(newer).when(moex).latest(eq(isin), eq(nextDay), any());
        var nextClock = Clock.offset(clock, java.time.Duration.ofDays(1));
        assertThatThrownBy(() -> refresh(id, nextClock)).isInstanceOf(ResponseStatusException.class);
        assertThat(refreshes.retainedQuotes(id, nextDay)).containsExactly(newer);
        when(moex.latest("DEMOF", nextDay)).thenReturn(newer);
        refresh(id, nextClock);
        org.mockito.Mockito.doThrow(unavailable)
                .when(moex).latest(eq(isin), any(LocalDate.class), any());
        assertThat(live.at(owner, accounts, seven).covered()).isEqualByComparingTo("105");
        assertThat(live.at(owner, accounts, nextDay).covered()).isEqualByComparingTo("110");
    }

    @Test
    void reusedTickerKeepsTwoVerifiedClosesAndCannotTransferALegacyDisclosure() {
        var account = addAccount("Reused ticker");
        var accounts = List.of(account);
        var older = seven.minusDays(10);
        var newer = older.plusDays(1);
        var close = seven.minusDays(7);
        String replacement = "XX0000000025";
        trade(account.id(), older.toString(), Type.BUY, "REUSED", "1", "40", "fund");
        trade(account.id(), newer.toString(), Type.SELL, "REUSED", "1", "40", "fund");
        exposures.recordAlias(owner, new ExposureMappings.DatedTicker("REUSED", older), isin);
        exposures.recordAlias(owner, new ExposureMappings.DatedTicker("REUSED", newer), replacement);
        legacyDisclosure("REUSED", older);
        stubClose(isin, seven, close, "RUB", 70);
        stubClose(replacement, seven, close, "RUB", 40);
        refresh(account.id(), Clock.fixed(seven.atStartOfDay().toInstant(ZoneOffset.UTC), ZoneOffset.UTC));
        assertThat(refreshes.retainedQuotes(account.id(), seven)).hasSize(2);
        org.mockito.Mockito.reset(moex);
        var report = live.at(owner, accounts, seven);
        assertThat(holding(report, isin).mapping()).isNull();
        assertThat(holding(report, replacement).mapping()).isNull();
        assertThat(holding(report, isin).rubles()).isEqualByComparingTo("70");
        assertThat(holding(report, replacement).rubles()).isEqualByComparingTo("-40");
        assertThat(report.covered()).isEqualByComparingTo("30");
        var stale = live.at(owner, accounts, seven.plusDays(1));
        assertTotals(stale, "30", "0");
        assertThat(stale.excluded()).isEqualTo(2);
    }

    @Test
    void pricedLegacyHoldingWithoutInstrumentTypeRemainsCoveredAndUnclassified() {
        var account = addAccount("Legacy portfolio");
        transfer(account.id(), "2026-11-25", Type.TRANSFER_IN, "100");
        ledger.add(owner, account.id(),
                new Entry(0, "2026-11-25", Type.BUY, isin, "1", "100", "", "RUB", "0"), null);
        int removed = app.getBean(JdbcClient.class).sql("""
                DELETE FROM investment_transaction_instrument_type
                WHERE transaction_id IN (
                    SELECT id FROM investment_transaction WHERE account_id = ? AND type = 'BUY'
                )
                """).param(account.id()).update();
        assertThat(removed).isOne();
        stubClose(isin, seven, seven, "RUB", 100);

        var report = live.at(owner, List.of(account), seven);
        assertTotals(report, "100", "100");
        assertThat(report.unpriced()).isZero();
        assertBreakdown(report.ownership(), Map.of("unknown", "100"));
        assertBreakdown(report.lookThrough(), Map.of("unknown", "100"));
    }

    @Test
    void historicalTickerAndFxNeedDatedEvidence() {
        var fxAccount = addAccount("FX portfolio");
        var fxAccounts = List.of(fxAccount);
        String foreign = "XX0000000041";
        transfer(fxAccount.id(), tradeDate.toString(), Type.TRANSFER_IN, "1");
        trade(fxAccount.id(), tradeDate.toString(), Type.BUY, foreign, "1", "1", "equity");
        when(moex.latest(eq(foreign), any(LocalDate.class), any())).thenReturn(
                quote(foreign, tradeDate, "USD", 1));
        var missingFx = live.at(owner, fxAccounts, LocalDate.parse("2026-11-26"));
        assertThat(missingFx.unpriced()).isOne();
        assertThat(missingFx.holdings().getFirst().value()).isEqualByComparingTo("1");
        assertThat(missingFx.holdings().getFirst().rubles()).isNull();
        assertThat(live.at(owner, fxAccounts, LocalDate.parse("2026-11-27")).covered())
                .isEqualByComparingTo("90");
        assertThat(live.at(owner, fxAccounts, LocalDate.parse("2026-12-01")).covered())
                .isEqualByComparingTo("95");

        // No report preceded the ticker reassignment.
        String replacement = "XX0000000025";
        when(moex.stableInstrumentId("REUSED", seven)).thenReturn(replacement);
        stubClose(replacement, seven, seven, "RUB", 4000);
        trade(fxAccount.id(), tradeDate.toString(), Type.BUY, "REUSED", "1", "1", "fund");
        transfer(fxAccount.id(), tradeDate.toString(), Type.TRANSFER_IN, "1");
        stubClose(foreign, seven, seven, "USD", 1);
        var historical = live.at(owner, fxAccounts, seven);
        assertThat(historical.covered()).isEqualByComparingTo("95");
        assertThat(historical.unpriced()).isOne();
        var oldHolding = holding(historical, "REUSED");
        assertThat(oldHolding.value()).isNull();
        assertThat(oldHolding.mapping()).isNull();
        verify(moex).stableInstrumentId("REUSED", tradeDate);
        verify(moex, never()).stableInstrumentId("REUSED", seven);
        verify(moex, never()).latest(eq(replacement), eq(seven), any());
    }

    @Test
    void tickerPurchaseAndIsinSaleNetBeforeFirstReport() throws Exception {
        var closedAccount = addAccount("Closed position");
        var liveLedger = MockMvcBuilders.standaloneSetup(new InvestmentLedgerController(ledger,
                app.getBean(InstrumentCatalogue.class), liveMarkets, rates, app.getBean(CurrencyBalances.class),
                app.getBean(StockRefreshes.class), app.getBean(InvestmentOverview.class))).build();
        var buyDate = LocalDate.parse("2026-11-26");
        var sellDate = buyDate.plusDays(1);
        when(moex.stableInstrumentId("CLOSED", buyDate)).thenReturn(isin);
        String ledgerRoute = "/investments/2026-11/accounts/" + closedAccount.id() + "/ledger";
        liveLedger.perform(post(ledgerRoute).principal(() -> owner)
                .param("date", buyDate.toString()).param("type", "BUY").param("instrument", "CLOSED")
                .param("units", "1").param("unitPrice", "40").param("currency", "RUB"))
                .andExpect(status().is3xxRedirection());
        when(moex.stableInstrumentId("CLOSED", buyDate)).thenReturn(null);
        liveLedger.perform(post(ledgerRoute).principal(() -> owner)
                .param("date", sellDate.toString()).param("type", "SELL").param("instrument", isin)
                .param("units", "1").param("unitPrice", "40").param("currency", "RUB"))
                .andExpect(status().is3xxRedirection());
        var closed = live.at(owner, List.of(closedAccount), sellDate);
        assertThat(closed.holdings()).isEmpty();
        assertTotals(closed, "0", "0");
        assertThat(closed.unpriced()).isZero();
        verify(moex, never()).latest(eq(isin), eq(sellDate), any());
    }

    private void legacyDisclosure(String ticker, LocalDate date) {
        app.getBean(JdbcClient.class).sql("""
                INSERT INTO fire_exposure_mapping (owner, instrument, effective, source, direct, classes, factors)
                VALUES (?, ?, ?, 'Legacy ticker disclosure', 'fund', 'equity=100', 'Energy=100')
                """).params(owner, ticker, date.toString()).update();
    }

    private StockRefreshes.Saved refresh(long account, Clock clock) {
        return refreshes.refresh(account, ledger.read(owner, account), clock);
    }

    private void transfer(long account, String date, Type type, String amount) {
        ledger.add(owner, account, new Entry(0, date, type, "", "", "", amount, "RUB", "0"), null);
    }

    private void trade(long account, String date, Type type, String symbol, String units, String price, String assetType) {
        ledger.add(owner, account, new Entry(0, date, type, symbol, units, price, "", "RUB", "0", assetType), null);
    }

    private FireStore.Account addAccount(String name) {
        app.getBean(InvestmentStore.class).addAccount(owner, name);
        return store.accounts(owner).stream().filter(account -> account.name().equals(name)).findFirst().orElseThrow();
    }

    private Document renderReport() throws Exception {
        var response = mvc.perform(get("/fire/allocation").principal(() -> owner).param("date", seven.toString()))
                .andExpect(status().isOk()).andReturn().getResponse();
        return Jsoup.parse(response.getContentAsString(StandardCharsets.UTF_8));
    }

    private MockHttpServletRequestBuilder disclosure(String user, String instrument, String effective, String source) {
        return post("/fire/allocation").principal(() -> user).param("date", seven.toString())
                .param("instrument", instrument).param("effective", effective).param("source", source);
    }

    private static CapitalAllocation.Holding holding(CapitalAllocation.Report report, String identifier) {
        var matches = report.holdings().stream().filter(h -> identifier.equals(h.identifier())).toList();
        assertThat(matches).hasSize(1);
        return matches.getFirst();
    }

    private void stubClose(String id, LocalDate asOf, LocalDate close, String currency, int price) {
        doReturn(quote(id, close, currency, price)).when(moex).latest(eq(id), eq(asOf), any());
    }

    private static MarketValuations.Quote quote(String isin, LocalDate date, String currency, int price) {
        return new MarketValuations.Quote(isin, date, "TEST", currency, BigDecimal.valueOf(price), null, null);
    }

    private static void assertTotals(CapitalAllocation.Report report, String valued, String covered) {
        assertThat(report.valued()).isEqualByComparingTo(valued);
        assertThat(report.covered()).isEqualByComparingTo(covered);
    }

    private static void assertBreakdown(Map<String, BigDecimal> actual, Map<String, String> expected) {
        assertThat(actual.keySet()).containsExactlyInAnyOrderElementsOf(expected.keySet());
        expected.forEach((bucket, value) -> assertThat(actual.get(bucket)).isEqualByComparingTo(value));
        assertThat(actual.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("100");
    }

    @Test
    void mixedQuoteAgesReconcileMappedAndUnknownExposure() {
        var account = addAccount("Mixed quote ages");
        var accounts = List.of(account);
        var date = LocalDate.of(2026, 11, 28);
        String stale = "XX0000000025", missing = "XX0000000017";
        for (var id : List.of(isin, stale, missing)) trade(account.id(), tradeDate.toString(), Type.BUY, id, "1", "1", "fund");
        transfer(account.id(), tradeDate.toString(), Type.TRANSFER_IN, "3");
        stubClose(isin, date, date.minusDays(7), "RUB", 100);
        stubClose(stale, date, date.minusDays(8), "RUB", 200);
        var report = live.at(owner, accounts, date);
        assertTotals(report, "300", "100");
        assertBreakdown(report.factors(), Map.of("unknown", "100"));
        exposures.save(owner, new ExposureMappings.Mapping(isin, date, "Factsheet", Map.of(), Map.of(),
                Map.of("Energy", BigDecimal.valueOf(60))), "fund");
        report = live.at(owner, accounts, date);
        assertTotals(report, "300", "100");
        assertThat(report.unpriced()).isOne();
        assertThat(report.excluded()).isOne();
        assertThat(holding(report, stale).rubles()).isEqualByComparingTo("200");
        assertBreakdown(report.factors(), Map.of("Energy", "60", "unknown", "40"));
    }

    @Test
    void suppressesWeightsWhenCoveredCapitalIsZero() {
        assertThat(CapitalAllocation.summarize(List.of(), List.of()).percent(java.math.BigDecimal.ZERO)).isNull();
    }
}
