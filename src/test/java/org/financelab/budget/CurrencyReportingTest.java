package org.financelab.budget;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.util.LinkedMultiValueMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.GenericWebApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CurrencyReportingTest {
    @TempDir Path directory;

    @Test
    void scheduledCouponStaysSeparateFromLaterPurchasesAndCreditedIncome() throws Exception {
        try (var app = start()) {
            var mvc = MockMvcBuilders.webAppContextSetup(app).build();
            var store = app.getBean(InvestmentStore.class);
            var month = YearMonth.of(2026, 12);
            store.addAccount("owner-a", "Synthetic fixed coupon");
            long id = store.read("owner-a", month).getLast().id();
            String ledger = "/investments/2026-12/accounts/" + id + "/ledger";
            String path = ledger + "/coupons";
            assertThat(page(mvc, ledger).select("a[href='" + path + "']")).hasSize(1);
            assertThat(page(mvc, path).text()).contains("график выплат не введён");
            String bond = "XX0000000025";
            mvc.perform(post(ledger).principal(() -> "owner-a").param("date", "2026-11-27")
                    .param("type", "BUY").param("currency", "RUB").param("instrument", bond)
                    .param("units", "2").param("unitPrice", "1000")).andExpect(status().isFound());
            // A second synthetic bond has no payment schedule in this month.
            mvc.perform(post(ledger).principal(() -> "owner-a").param("date", "2026-11-27")
                    .param("type", "BUY").param("currency", "RUB").param("instrument", "XX0000000041")
                    .param("units", "3").param("unitPrice", "500")).andExpect(status().isFound());
            var terms = new LinkedMultiValueMap<String, String>();
            Map.of("instrument", bond, "paymentDate", "2026-12-03", "recordDate", "2026-11-30",
                    "perUnit", "30", "currency", "RUB", "dayCount", "Actual/365 Fixed").forEach(terms::set);
            mvc.perform(post(path).principal(() -> "owner-a").params(terms)).andExpect(status().isFound());
            assertThat(page(mvc, path).expectFirst("[data-expected]").text()).contains("неизвестна");
            terms.set("confirmEntitlement", "true");
            mvc.perform(post(path).principal(() -> "owner-a").params(terms)).andExpect(status().isFound());
            var report = page(mvc, path);
            assertThat(report.select("[data-expected]").eachText()).containsExactly("Ожидаемая выплата: 60 RUB");
            assertThat(report.text()).contains("2026-12-03", "2026-11-30", "Actual/365 Fixed",
                    "Для облигаций без графика сумма купонов неизвестна");
            var transactions = app.getBean(InvestmentLedger.class);
            assertThat(transactions.income("owner-a", month, month)).isEmpty();

            mvc.perform(post(ledger).principal(() -> "owner-a").param("date", "2026-12-01")
                    .param("type", "BUY").param("currency", "RUB").param("instrument", bond)
                    .param("units", "1").param("unitPrice", "1000")).andExpect(status().isFound());
            var positions = app.getBean(MarketValuations.class).asOf(transactions.read("owner-a", id), month.atDay(1));
            assertThat(positions).filteredOn(position -> position.instrument().equals(bond))
                    .extracting(MarketValuations.Position::units).containsExactly("3");
            assertThat(page(mvc, path).select("[data-expected]").eachText())
                    .containsExactly("Ожидаемая выплата: 60 RUB");

            mvc.perform(post(ledger).principal(() -> "owner-a").param("date", "2026-12-03")
                    .param("type", "COUPON").param("currency", "RUB").param("instrument", bond)
                    .param("amount", "57")).andExpect(status().isFound());
            var income = transactions.income("owner-a", month, month);
            assertThat(income).containsOnlyKeys(new InvestmentLedger.IncomeKey(id, month));
            assertThat(income.get(new InvestmentLedger.IncomeKey(id, month)).rubles()).isEqualByComparingTo("57");
            assertThat(page(mvc, path).select("[data-expected]").eachText())
                    .containsExactly("Ожидаемая выплата: 60 RUB");
            mvc.perform(get(path).principal(() -> "owner-b")).andExpect(status().isNotFound());
            mvc.perform(post(path).principal(() -> "owner-b").params(terms)).andExpect(status().isNotFound());
            terms.set("recordDate", "2026-12-04");
            mvc.perform(post(path).principal(() -> "owner-a").params(terms)).andExpect(status().isUnprocessableContent());
            assertThat(page(mvc, path).expectFirst("[data-expected]").text()).contains("60 RUB");
        }
    }

    @Test
    void ledgerShowsOriginalForeignSnapshotAndWithholdsAnIncompleteRubleTotal() throws Exception {
        try (var app = start()) {
            var mvc = MockMvcBuilders.webAppContextSetup(app).build();
            var store = app.getBean(InvestmentStore.class);
            var month = YearMonth.of(2026, 11);
            store.addAccount("owner-a", "Ledger snapshot FX");
            long account = store.read("owner-a", month).getLast().id();
            var date = month.atEndOfMonth();
            var amount = new BigDecimal("100");
            var figures = new InvestmentStore.Figures(0, 0);
            var path = "/investments/2026-12/accounts/" + account + "/ledger";
            var savedRate = new ExchangeRates.Rate(new BigDecimal("90"), date, "Saved USD");
            store.saveMonth("owner-a", account, month, figures, date,
                    List.of(new ExchangeRates.Part("USD", amount, savedRate)));

            var recorded = page(mvc, path);
            assertThat(recorded.expectFirst("[data-snapshot-period]").text()).isEqualTo("2026-11");
            assertThat(recorded.expectFirst("[data-snapshot-value]").text()).contains("9 000 ₽", "100 USD");

            store.saveMonth("owner-a", account, month, figures, date,
                    List.of(new ExchangeRates.Part("USD", amount, null)));
            var incomplete = page(mvc, path).expectFirst("[data-snapshot-value]");
            assertThat(incomplete.text()).contains("Неполный итог", "100 USD").doesNotContain("9 000 ₽");
        }
    }

    @Test
    void savedClosingAndDatedLedgerValueAppearIndependentlyInInvestmentsAndFire() throws Exception {
        try (var app = start()) {
            var mvc = MockMvcBuilders.webAppContextSetup(app).build();
            var investments = app.getBean(InvestmentStore.class);
            investments.addAccount("owner-a", "FX account");
            long account = investments.read("owner-a", YearMonth.of(2026, 11)).getLast().id();
            String investmentPath = "/investments/2026-11";
            String accountPath = investmentPath + "/accounts/" + account;
            String ledgerPath = accountPath + "/ledger";

            mvc.perform(post(accountPath).principal(() -> "owner-a")
                    .param("closingValue-USD", "100.00").param("creditedIncome", "0")).andExpect(status().isFound());
            mvc.perform(post(ledgerPath).principal(() -> "owner-a").param("date", "2026-11-27")
                    .param("type", "TRANSFER_IN").param("currency", "USD").param("amount", "100"))
                    .andExpect(status().isFound());
            mvc.perform(post(ledgerPath).principal(() -> "owner-a").param("date", "2026-11-27")
                    .param("type", "BUY").param("currency", "USD").param("instrument", "FXDEMO")
                    .param("units", "2").param("unitPrice", "50")).andExpect(status().isFound());

            mvc.perform(post("/fire/accounts").principal(() -> "owner-a").param("accountIds", Long.toString(account)))
                    .andExpect(status().isFound());
            for (String path : new String[]{investmentPath, "/fire"}) {
                var document = Jsoup.parse(mvc.perform(get(path).principal(() -> "owner-a")).andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
                var valuation = path.equals("/fire") ? document.expectFirst(".account-valuations")
                        : document.expectFirst("#account-" + account + " .account-valuations");
                assertThat(valuation.expectFirst("[data-closing-rub]").text()).isEqualTo("9 000 ₽");
                assertThat(valuation.expectFirst("[data-market-rub]").text()).isEqualTo("10 800 ₽");
                assertThat(valuation.select("dt").eachText()).allMatch(text -> text.endsWith("2026-11-30"));
            }

            mvc.perform(post(ledgerPath).principal(() -> "owner-a").param("date", "2026-11-27")
                    .param("type", "BUY").param("currency", "USD").param("instrument", "NOQUOTE")
                    .param("units", "1").param("unitPrice", "1")).andExpect(status().isFound());
            var incomplete = Jsoup.parse(mvc.perform(get("/fire").principal(() -> "owner-a"))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(incomplete.expectFirst("[data-closing-rub]").text()).isEqualTo("9 000 ₽");
            assertThat(incomplete.expectFirst("[data-market-rub]").text()).contains("NOQUOTE");
        }
    }

    @Test
    void afterRolloverMarketValuesShareMonthEndWhileClosingSnapshotsKeepTheirOwnDatesAndFx() throws Exception {
        try (var app = start()) {
            var mvc = MockMvcBuilders.webAppContextSetup(app).build();
            var store = app.getBean(InvestmentStore.class);
            var ledger = app.getBean(InvestmentLedger.class);
            var month = YearMonth.of(2026, 11);
            var firstDate = month.atDay(15);
            var secondDate = month.atDay(27);
            store.addAccount("owner-a", "Earlier closing");
            store.addAccount("owner-a", "Later closing");
            var accounts = store.read("owner-a", month);
            long a = accounts.stream().filter(item -> item.name().equals("Earlier closing")).findFirst().orElseThrow().id();
            long b = accounts.stream().filter(item -> item.name().equals("Later closing")).findFirst().orElseThrow().id();
            var figures = new InvestmentStore.Figures(0, 0);
            store.saveMonth("owner-a", a, month, figures, firstDate, List.of(new ExchangeRates.Part("USD",
                    new BigDecimal("100"), new ExchangeRates.Rate(new BigDecimal("80"), firstDate, "Saved USD"))));
            store.saveMonth("owner-a", b, month, figures, secondDate, List.of(new ExchangeRates.Part("EUR",
                    new BigDecimal("50"), new ExchangeRates.Rate(new BigDecimal("95"), secondDate, "Saved EUR"))));
            ledger.add("owner-a", a, new InvestmentLedger.Entry(0, "2026-11-15", InvestmentLedger.Type.TRANSFER_IN,
                    "", "", "", "100", "USD", ""), null);
            ledger.add("owner-a", a, new InvestmentLedger.Entry(0, "2026-11-29", InvestmentLedger.Type.BUY,
                    "FXDEMO", "2", "50", "", "USD", ""), null);
            ledger.add("owner-a", b, new InvestmentLedger.Entry(0, "2026-11-28", InvestmentLedger.Type.TRANSFER_IN,
                    "", "", "", "50", "EUR", ""), null);
            ledger.add("owner-a", b, new InvestmentLedger.Entry(0, "2026-12-01", InvestmentLedger.Type.TRANSFER_IN,
                    "", "", "", "1000", "EUR", ""), null);
            mvc.perform(post("/fire/accounts").principal(() -> "owner-a")
                    .param("accountIds", Long.toString(a), Long.toString(b))).andExpect(status().isFound());

            for (String path : List.of("/investments/2026-11", "/fire")) {
                var page = Jsoup.parse(mvc.perform(get(path).principal(() -> "owner-a")).andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
                boolean fire = path.equals("/fire");
                var total = page.expectFirst(fire ? "#fire-market-capital" : "#market-portfolio-value");
                assertThat(total.previousElementSibling().text()).endsWith("2026-11-30");
                assertThat(total.text()).isEqualTo("15 800 ₽");
                assertThat(page.expectFirst(fire ? "#fire-capital" : "#portfolio-value").text()).isEqualTo("12 750 ₽");
                var earlier = fire ? page.expectFirst("#fire-accounts-form input[value=" + a + "]").parent().parent()
                        : page.expectFirst("#account-" + a);
                var later = fire ? page.expectFirst("#fire-accounts-form input[value=" + b + "]").parent().parent()
                        : page.expectFirst("#account-" + b);
                assertThat(earlier.select(".account-valuations dt").eachText()).containsExactly(
                        "Остаток на конец месяца · 2026-11-15", "Рыночная стоимость по операциям · 2026-11-30");
                assertThat(later.select(".account-valuations dt").eachText()).containsExactly(
                        "Остаток на конец месяца · 2026-11-27", "Рыночная стоимость по операциям · 2026-11-30");
                assertThat(earlier.expectFirst("[data-closing-rub]").text()).isEqualTo("8 000 ₽");
                assertThat(later.expectFirst("[data-closing-rub]").text()).isEqualTo("4 750 ₽");
                assertThat(earlier.expectFirst("[data-market-rub]").text()).isEqualTo("10 800 ₽");
                assertThat(later.expectFirst("[data-market-rub]").text()).isEqualTo("5 000 ₽");
            }
        }
    }

    @Test
    void datedOpeningCountsOnceUntilTheMonthlySnapshotSupersedesIt() throws Exception {
        try (var app = start()) {
            var mvc = MockMvcBuilders.webAppContextSetup(app).build();
            var store = app.getBean(InvestmentStore.class);
            var month = YearMonth.of(2026, 11);
            store.addAccount("owner-a", "Imported account");
            long account = store.read("owner-a", month).getLast().id();
            String path = "/investments/2026-11/accounts/" + account;
            app.getBean(FireStore.class).saveAccounts("owner-a", List.of(account));
            mvc.perform(post(path + "/ledger/opening").principal(() -> "owner-a")
                    .param("openingDate", "2026-11-15").param("openingValue", "52000")).andExpect(status().isFound());
            mvc.perform(post(path + "/ledger").principal(() -> "owner-a")
                    .param("date", "2026-11-27").param("type", "COUPON").param("currency", "RUB").param("amount", "300"))
                    .andExpect(status().isFound());
            for (String route : List.of("/investments/2026-11", "/fire")) {
                var values = page(mvc, route).expectFirst(route.equals("/fire") ? ".account-valuations"
                        : "#account-" + account + " .account-valuations");
                assertThat(values.select("dt").eachText()).containsExactly(
                        "Начальная позиция · 2026-11-15", "Рыночная стоимость по операциям · 2026-11-30");
                assertThat(values.expectFirst("[data-closing-rub]").text()).isEqualTo("52 000 ₽");
                assertThat(values.expectFirst("[data-market-rub]").text()).contains("Неизвестен состав начальной позиции");
            }
            mvc.perform(post(path).principal(() -> "owner-a").param("closingValue-USD", "100").param("creditedIncome", "325"))
                    .andExpect(status().isFound());
            for (String route : List.of("/investments/2026-11", "/fire")) {
                var values = page(mvc, route).expectFirst(route.equals("/fire") ? ".account-valuations"
                        : "#account-" + account + " .account-valuations");
                assertThat(values.select("dt").first().text()).isEqualTo("Остаток на конец месяца · 2026-11-30");
                assertThat(values.expectFirst("[data-closing-rub]").text()).isEqualTo("9 000 ₽");
                assertThat(values.expectFirst("[data-market-rub]").text()).contains("Неизвестен состав начальной позиции");
            }
        }
    }

    @Test
    void rubleOnlyClosingKeepsItsSavedDayAfterReopenWhileTheLedgerUsesMonthEnd() throws Exception {
        var november = YearMonth.of(2026, 11);
        var midmonth = new BudgetPeriod(november.toString()) {
            @Override LocalDate todayInMoscow() { return november.atDay(15); }
        };
        long account;
        String report = "/investments/2026-11";
        try (var app = start(null, midmonth)) {
            var mvc = MockMvcBuilders.webAppContextSetup(app).build();
            var store = app.getBean(InvestmentStore.class);
            store.addAccount("owner-a", "RUB snapshot");
            account = store.read("owner-a", november).getLast().id();
            String path = report + "/accounts/" + account;
            mvc.perform(post(path).principal(() -> "owner-a").param("closingValue", "8000").param("creditedIncome", "0"))
                    .andExpect(status().isFound());
            mvc.perform(post(path + "/ledger").principal(() -> "owner-a").param("date", "2026-11-27")
                    .param("type", "TRANSFER_IN").param("currency", "RUB").param("amount", "200")).andExpect(status().isFound());
            mvc.perform(post(path + "/ledger").principal(() -> "owner-a").param("date", "2026-11-28")
                    .param("type", "BUY").param("currency", "RUB").param("instrument", "XX0000000017")
                    .param("units", "2").param("unitPrice", "100")).andExpect(status().isFound());
            app.getBean(FireStore.class).saveAccounts("owner-a", List.of(account));
        }
        try (var app = start()) {
            var mvc = MockMvcBuilders.webAppContextSetup(app).build();
            for (String path : List.of(report, "/fire")) {
                var values = page(mvc, path).expectFirst(path.equals("/fire") ? ".account-valuations"
                        : "#account-" + account + " .account-valuations");
                assertThat(values.select("dt").eachText()).containsExactly("Остаток на конец месяца · 2026-11-15",
                        "Рыночная стоимость по операциям · 2026-11-30");
                assertThat(values.expectFirst("[data-closing-rub]").text()).isEqualTo("8 000 ₽");
                assertThat(values.expectFirst("[data-market-rub]").text()).isEqualTo("240 ₽");
            }
        }
    }

    @Test
    void creditedPayoutsUseBookedRatesAndStayIncompleteUntilAMissingRateOrMonthlySnapshotIsRecorded() throws Exception {
        try (var app = start()) {
            var mvc = MockMvcBuilders.webAppContextSetup(app).build();
            var store = app.getBean(InvestmentStore.class);
            store.addAccount("owner-a", "Mixed payout account");
            long id = store.read("owner-a", YearMonth.of(2026, 10)).getLast().id();
            String report = "/investments/2026-10";
            String account = report + "/accounts/" + id;
            String ledger = account + "/ledger";
            app.getBean(FireStore.class).saveAccounts("owner-a", List.of(id));
            mvc.perform(post(ledger).principal(() -> "owner-a").param("date", "2026-10-20")
                    .param("type", "COUPON").param("amount", "10").param("currency", "USD").param("exchangeRate", "90"))
                    .andExpect(status().isFound());
            assertPayoutReports(mvc, report, "900 ₽");
            mvc.perform(post(ledger).principal(() -> "owner-a").param("date", "2026-10-21")
                    .param("type", "INTEREST").param("amount", "50.25").param("currency", "RUB")).andExpect(status().isFound());
            assertPayoutReports(mvc, report, "950,25 ₽");
            mvc.perform(post(ledger).principal(() -> "owner-a").param("date", "2026-10-22")
                    .param("type", "DIVIDEND").param("amount", "2").param("currency", "EUR")).andExpect(status().isFound());
            assertPayoutReports(mvc, report, "Неполный итог в ₽ · нет сохранённого курса");
            mvc.perform(post("/language").principal(() -> "owner-a").param("screen", report).param("language", "en"))
                    .andExpect(status().isSeeOther());
            assertPayoutReports(mvc, report, "Incomplete RUB total · missing stored exchange rate");
            assertThat(page(mvc, report).expectFirst("#account-" + id + " [data-ledger-income]").text())
                    .isEqualTo("Transaction income · missing stored exchange rate.");
            mvc.perform(post("/language").principal(() -> "owner-a").param("screen", report).param("language", "ru"))
                    .andExpect(status().isSeeOther());
            var euro = app.getBean(InvestmentLedger.class).read("owner-a", id).getFirst();
            mvc.perform(post(ledger + "/" + euro.id()).principal(() -> "owner-a").param("date", "2026-10-22")
                    .param("type", "DIVIDEND").param("amount", "2").param("currency", "EUR").param("exchangeRate", "100"))
                    .andExpect(status().isFound());
            assertPayoutReports(mvc, report, "1 150,25 ₽");
            assertThat(page(mvc, "/fire").select("#income-average")).isEmpty();
            mvc.perform(post(account).principal(() -> "owner-a").param("closingValue", "5000").param("creditedIncome", "1200"))
                    .andExpect(status().isFound());
            assertPayoutReports(mvc, report, "1 200 ₽");
            assertThat(page(mvc, "/fire").expectFirst("#income-average").text()).isEqualTo("1 200 ₽");
        }
    }

    private static void assertPayoutReports(MockMvc mvc, String report, String expected) throws Exception {
        assertThat(page(mvc, report).expectFirst("#portfolio-income").text()).isEqualTo(expected);
        assertThat(page(mvc, "/fire").expectFirst("#income-total").text()).isEqualTo(expected);
    }

    @Test
    void slowFailedStockRefreshAllowsAnUnrelatedLedgerSave() throws Exception {
        var first = Clock.fixed(Instant.parse("2026-11-28T12:00:00Z"), ZoneOffset.UTC);
        var next = Clock.offset(first, Duration.ofDays(1));
        var nextDate = LocalDate.of(2026, 11, 29);
        var isin = "XX0000000033";
        var quote = new MarketValuations.Quote(isin, nextDate.minusDays(2), "TEST", "RUB", BigDecimal.TEN, null, null);
        var verified = new MarketValuations.Quote(isin, nextDate.minusDays(1), "TEST", "RUB", BigDecimal.ONE, null, null);
        var providerPaused = new CountDownLatch(1);
        var releaseProvider = new CountDownLatch(1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var provider = new MoexQuotes() {
            @Override
            MarketValuations.Quote latest(String instrument, LocalDate date,
                                          Function<ExposureMappings.DatedTicker, String> datedIdentity) {
                if (!date.equals(nextDate)) return quote;
                if (calls.incrementAndGet() == 1) return verified;
                providerPaused.countDown();
                try {
                    if (!releaseProvider.await(15, TimeUnit.SECONDS)) {
                        throw new AssertionError("Timed out waiting to release the quote provider");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            }
        };

        try (var app = start(provider); var executor = Executors.newFixedThreadPool(2)) {
            var owner = "owner-a";
            var store = app.getBean(InvestmentStore.class);
            store.addAccount(owner, "Stock refresh");
            store.addAccount(owner, "Unrelated ledger");
            var accounts = store.read(owner, YearMonth.of(2026, 11));
            var stockAccount = accounts.stream().filter(a -> a.name().equals("Stock refresh")).findFirst().orElseThrow().id();
            var otherAccount = accounts.stream().filter(a -> a.name().equals("Unrelated ledger")).findFirst().orElseThrow().id();
            var trade = new InvestmentLedger.Entry(0, "2026-11-27", InvestmentLedger.Type.BUY,
                    isin, "1", "10", "", "RUB", "0");
            var deposit = new InvestmentLedger.Entry(0, "2026-11-29", InvestmentLedger.Type.TRANSFER_IN,
                    "", "", "", "100", "RUB", "0");
            var stocks = app.getBean(StockRefreshes.class);
            var initial = stocks.refresh(stockAccount, List.of(trade), first);
            var refresh = executor.submit(() ->
                    catchThrowable(() -> stocks.refresh(stockAccount, List.of(trade), next)));
            try {
                assertThat(providerPaused.await(5, TimeUnit.SECONDS)).isTrue();
                var ledger = app.getBean(InvestmentLedger.class);
                var save = executor.submit(() -> ledger.add(owner, otherAccount, deposit, null));
                assertThat(save.get(4, TimeUnit.SECONDS)).isTrue();
            } finally {
                releaseProvider.countDown();
            }
            assertThat(refresh.get(5, TimeUnit.SECONDS)).isInstanceOf(ResponseStatusException.class);
            assertThat(stocks.saved(stockAccount))
                    .isEqualTo(new StockRefreshes.Saved(initial.succeededAt(), initial.positions(), true));
            assertThat(stocks.retainedQuotes(stockAccount, nextDate)).containsExactly(verified);
        }
    }

    @Test
    void legacySnapshotShowsOffsettingAmbiguousTradesWithoutChangingTheReceipt() throws Exception {
        try (var app = start()) {
            var mvc = MockMvcBuilders.webAppContextSetup(app).build();
            var store = app.getBean(InvestmentStore.class);
            var month = YearMonth.of(2026, 11);
            store.addAccount("owner-a", "Legacy with offsetting ambiguous executions");
            long id = store.read("owner-a", month).getLast().id();
            String path = "/investments/2026-11/accounts/" + id + "/ledger";
            for (var trade : List.of(List.of("23", "BUY", "XX0000000033"),
                    List.of("25", "BUY", "DEMO"), List.of("26", "SELL", "DEMO"))) {
                mvc.perform(post(path).principal(() -> "owner-a").param("date", "2026-11-" + trade.get(0))
                    .param("type", trade.get(1)).param("instrument", trade.get(2)).param("units", "1")
                    .param("unitPrice", "40").param("currency", "RUB")).andExpect(status().isFound());
            }
            var entries = app.getBean(InvestmentLedger.class).read("owner-a", id);
            var archive = app.getBean(MarketValuations.class).asOf(entries, LocalDate.parse("2026-11-28"));
            var json = app.getBean(tools.jackson.databind.json.JsonMapper.class);
            var original = json.writeValueAsString(archive);
            assertThat(archive).hasSize(1);
            String stamp = "2026-11-28T12:00:00Z";
            app.getBean(JdbcClient.class).sql("""
                    INSERT INTO investment_stock_refresh(account_id,succeeded_at,positions,failed) VALUES (?,?,?,0)
                    """).params(id, stamp, original).update();
            var stocks = app.getBean(StockRefreshes.class);
            var fresh = stocks.current("owner-a", entries, Clock.fixed(Instant.parse(stamp), ZoneOffset.UTC));
            assertThat(fresh).hasSize(3);
            var panel = page(mvc, path).expectFirst("#market-valuations");
            var retained = json.readValue(panel.attr("data-quotes"), MarketValuations.Position[].class);
            assertThat(retained).containsExactlyElementsOf(fresh);
            assertThat(fresh).filteredOn(p -> p.instrument().equals("DEMO"))
                    .extracting(MarketValuations.Position::units).containsExactlyInAnyOrder("1", "-1");
            assertThat(fresh).filteredOn(p -> p.instrument().equals("DEMO"))
                    .allMatch(p -> p.price() == null && p.value() == null);
            assertThat(stocks.saved(id)).isEqualTo(new StockRefreshes.Saved(stamp, original, false));

            // A successful new snapshot remains historical even if offsetting trades are backdated later.
            var clock = Clock.fixed(Instant.parse("2026-11-29T12:00:00Z"), ZoneOffset.UTC);
            var onlyIsin = entries.stream().filter(e -> e.instrument().equals("XX0000000033")).toList();
            var identified = stocks.refresh(id, onlyIsin, clock);
            assertThat(stocks.forDisplay("owner-a", id, entries)).isEqualTo(identified);
        }
    }

    @Test
    void openingLegacyTickerSnapshotReconcilesTheDisplayWithoutReplacingTheManualReceipt() throws Exception {
        try (var app = start()) {
            var mvc = MockMvcBuilders.webAppContextSetup(app).build();
            var store = app.getBean(InvestmentStore.class);
            var month = YearMonth.of(2026, 11);
            store.addAccount("owner-a", "Archived mixed symbols");
            long id = store.read("owner-a", month).getLast().id();
            String path = "/investments/2026-11/accounts/" + id + "/ledger";
            String isin = "XX0000000033";
            for (var trade : List.of(List.of("23", "BUY", "DEMOF", "1"), List.of("24", "SELL", isin, "1"),
                    List.of("25", "BUY", isin, "0.5"), List.of("26", "BUY", "DEMOF", "0.5"))) {
                mvc.perform(post(path).principal(() -> "owner-a").param("date", "2026-11-" + trade.get(0))
                        .param("type", trade.get(1)).param("instrument", trade.get(2)).param("units", trade.get(3))
                        .param("unitPrice", "40").param("currency", "RUB")).andExpect(status().isFound());
            }
            var entries = app.getBean(InvestmentLedger.class).read("owner-a", id);
            var archive = app.getBean(MarketValuations.class).asOf(entries, LocalDate.parse("2026-11-28"));
            var json = app.getBean(tools.jackson.databind.json.JsonMapper.class);
            var original = json.writeValueAsString(archive);
            assertThat(archive).hasSize(2);
            assertThat(original).contains("-20");
            String stamp = "2026-11-28T11:00:00Z";
            app.getBean(JdbcClient.class).sql("""
                    INSERT INTO investment_stock_refresh(account_id, succeeded_at, positions, failed) VALUES (?,?,?,1)
                    """).params(id, stamp, original).update();
            var panel = page(mvc, path).expectFirst("#market-valuations");
            assertThat(panel.attr("data-succeeded-at")).isEqualTo(stamp);
            assertThat(panel.attr("data-failed")).isEqualTo("true");
            var positions = json.readValue(panel.attr("data-quotes"), MarketValuations.Position[].class);
            assertThat(positions).singleElement().satisfies(p -> {
                assertThat(p.instrument()).isEqualTo(isin);
                assertThat(p.units()).isEqualTo("1");
                assertThat(p.value()).isEqualTo("40");
            });
            assertThat(app.getBean(StockRefreshes.class).saved(id))
                    .isEqualTo(new StockRefreshes.Saved(stamp, original, true));
        }
    }

    @Test
    void refreshRetainsMissingRenamedQuoteButDropsAmbiguousLegacyPrice() {
        try (var app = start()) {
            var store = app.getBean(InvestmentStore.class);
            store.addAccount("owner-a", "Legacy price");
            long id = store.read("owner-a", YearMonth.of(2026, 11)).getLast().id();
            var date = LocalDate.parse("2026-11-27");
            var entries = List.of("ARCHIVED", "UNVERIFIED", "XX0000000017").stream().map(symbol ->
                    new InvestmentLedger.Entry(0, date.toString(), InvestmentLedger.Type.BUY,
                            symbol, "1", "40", "", "RUB", "")).toList();
            var markets = app.getBean(MarketValuations.class);
            var old = markets.positions(entries, date, symbol ->
                    new MarketValuations.Quote(symbol, date, "OLD", "RUB", new BigDecimal("40"), null, null));
            var json = app.getBean(tools.jackson.databind.json.JsonMapper.class);
            var snapshot = json.writeValueAsString(old);
            String stamp = "2026-11-28T11:00:00Z";
            app.getBean(JdbcClient.class).sql("""
                    INSERT INTO investment_stock_refresh(account_id,succeeded_at,positions,failed) VALUES (?,?,?,1)
                    """).params(id, stamp, snapshot).update();
            var stocks = app.getBean(StockRefreshes.class);
            var key = new ExposureMappings.DatedTicker("ARCHIVED", date);
            var mappings = app.getBean(ExposureMappings.class);
            mappings.recordAlias("owner-a", key, "XX0000000041");
            var refreshClock = Clock.fixed(Instant.parse("2026-11-29T11:00:00Z"), ZoneOffset.UTC);
            assertThatThrownBy(() -> stocks.refresh(id, entries, refreshClock))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
            assertThat(stocks.saved(id)).isEqualTo(new StockRefreshes.Saved(stamp, snapshot, true));

            mappings.markAmbiguous("owner-a", key);
            var display = stocks.forDisplay("owner-a", id, entries);
            assertThat(display.succeededAt()).isEqualTo(stamp);
            var rows = json.readValue(display.positions(), MarketValuations.Position[].class);
            assertThat(rows).filteredOn(row -> row.instrument().equals("ARCHIVED"))
                    .singleElement().satisfies(row -> assertThat(row.value()).isNull());
            assertThat(rows).filteredOn(row -> row.instrument().equals("XX0000000017"))
                    .singleElement().satisfies(row -> assertThat(row.value()).isEqualTo("40"));
            assertThat(stocks.saved(id).positions()).isEqualTo(snapshot);

            var refreshed = stocks.refresh(id, entries, refreshClock);
            var saved = stocks.saved(id);
            assertThat(saved).isEqualTo(refreshed);
            assertThat(saved.succeededAt()).isEqualTo(refreshClock.instant().toString());
            assertThat(saved.failed()).isFalse();
            var savedRows = json.readValue(saved.positions(), MarketValuations.Position[].class);
            assertThat(savedRows).filteredOn(row -> row.instrument().equals("ARCHIVED"))
                    .singleElement().satisfies(row -> {
                        assertThat(row.units()).isEqualTo("1");
                        assertThat(row.tradeDate()).isNull();
                        assertThat(row.price()).isNull();
                        assertThat(row.value()).isNull();
                    });
            assertThat(savedRows).filteredOn(row -> row.instrument().equals("UNVERIFIED"))
                    .singleElement().satisfies(row -> {
                        assertThat(row.units()).isEqualTo("1");
                        assertThat(row.tradeDate()).isNull();
                        assertThat(row.price()).isNull();
                        assertThat(row.value()).isNull();
                    });
            assertThat(savedRows).filteredOn(row -> row.instrument().equals("XX0000000017"))
                    .singleElement().satisfies(row -> assertThat(row.value()).isEqualTo("120"));
        }
    }

    @Test
    void stockSourceKeepsItsPartialSnapshotWhenAPreviouslyDatedQuoteDisappears() throws Exception {
        var first = Clock.fixed(Instant.parse("2026-11-28T20:59:00Z"), ZoneOffset.UTC);
        var next = Clock.fixed(Instant.parse("2026-11-29T20:59:00Z"), ZoneOffset.UTC);
        var tradeDate = LocalDate.parse("2026-11-27");
        var provider = new MoexQuotes() {
            @Override
            MarketValuations.Quote latest(String instrument, LocalDate date,
                    java.util.function.Function<ExposureMappings.DatedTicker, String> identify) {
                if (instrument.equals("NOQUOTE") || (instrument.equals("XX0000000025") && date.isAfter(tradeDate.plusDays(1)))) {
                    return null;
                }
                return new MarketValuations.Quote(instrument, tradeDate, "TEST", "RUB", new BigDecimal("120"), null, null);
            }
        };
        var trades = List.of("XX0000000017", "XX0000000025", "NOQUOTE").stream().map(instrument ->
                new InvestmentLedger.Entry(0, "2026-11-27", InvestmentLedger.Type.BUY,
                        instrument, "2", "100", "", "RUB", "")).toList();
        long account;
        StockRefreshes.Saved success;
        try (var app = start(provider)) {
            var store = app.getBean(InvestmentStore.class);
            store.addAccount("owner-a", "Stock snapshot");
            account = store.read("owner-a", YearMonth.of(2026, 11)).getLast().id();
            var stocks = app.getBean(StockRefreshes.class);
            assertThat(stocks.saved(account).succeededAt()).isNull();
            success = stocks.refresh(account, trades, first);
            assertThat(success.succeededAt()).isEqualTo(first.instant().toString());
            assertThat(success.positions()).contains("2026-11-27", "TEST", "240", "XX0000000017", "XX0000000025", "NOQUOTE");
        }
        try (var app = start(provider)) {
            var stocks = app.getBean(StockRefreshes.class);
            assertThat(stocks.saved(account)).isEqualTo(success);
            assertThatThrownBy(() -> stocks.refresh(account, trades, next))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
            String path = "/investments/2026-11/accounts/" + account + "/ledger";
            var mvc = MockMvcBuilders.webAppContextSetup(app).build();
            var panel = page(mvc, path).expectFirst("#market-valuations");
            assertThat(panel.attr("data-succeeded-at")).isEqualTo(success.succeededAt());
            assertThat(panel.attr("data-quotes")).isEqualTo(success.positions());
            assertThat(panel.attr("data-failed")).isEqualTo("true");
            mvc.perform(get(path).principal(() -> "owner-b")).andExpect(status().isNotFound());
            mvc.perform(post(path + "/valuations").principal(() -> "owner-b")).andExpect(status().isNotFound());

            var recovered = stocks.refresh(account, List.of(trades.getFirst(), trades.getLast()), next);
            assertThat(recovered.succeededAt()).isEqualTo(next.instant().toString());
            assertThat(recovered.positions()).contains("XX0000000017", "NOQUOTE").doesNotContain("XX0000000025");
            assertThat(stocks.saved(account)).isEqualTo(recovered);
        }
    }

    @Test
    void budgetsConsolidateByMonthAndYearAndRetainOriginalsWhenRatesAreMissing() throws Exception {
        try (var app = start()) {
            var mvc = MockMvcBuilders.webAppContextSetup(app).build();
            for (String month : new String[]{"2026-11", "2026-10"}) {
                mvc.perform(post("/months/" + month).principal(() -> "owner-a")
                        .param("revision", "0").param("planRevision", "0")
                        .param("income", "0").param("contributions", "0")
                        .param("income-USD", "100").param("income-EUR", "50"))
                        .andExpect(status().isFound());
                var page = Jsoup.parse(mvc.perform(get("/months/" + month).principal(() -> "owner-a"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
                assertThat(page.expectFirst("#actual-income").text()).contains("100 USD", "50 EUR",
                        month.endsWith("11") ? "14 000 ₽" : "Неполный итог в ₽");
            }
            var annual = Jsoup.parse(mvc.perform(get("/years/2026").principal(() -> "owner-a"))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(annual.expectFirst("#year-income").text()).contains("Неполный итог в ₽", "200 USD", "100 EUR");
        }
    }

    @Test
    void fxRefreshPageKeepsTheDisplayedRateAndSuccessTimeAfterAnUnsuccessfulAttempt() throws Exception {
        try (var app = start()) {
            var mvc = MockMvcBuilders.webAppContextSetup(app).build();
            var fresh = Jsoup.parse(mvc.perform(get("/exchange-rates").principal(() -> "owner-a")
                            .param("date", "2026-11-29")).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(fresh.expectFirst("#fx-no-success").text()).contains("Обновлений ещё не было");
            assertThat(fresh.expectFirst("input[name=date]").val()).isEqualTo("2026-11-29");

            mvc.perform(post("/exchange-rates").principal(() -> "owner-a").param("date", "2026-11-29"))
                    .andExpect(status().isFound());
            var successful = Jsoup.parse(mvc.perform(get("/exchange-rates").principal(() -> "owner-a")
                            .param("date", "2026-11-29")).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(successful.expectFirst("#fx-usd").text()).contains("90 ₽", "2026-11-27");
            var result = mvc.perform(post("/exchange-rates").principal(() -> "owner-a")
                            .param("date", "2026-11-26").param("displayedDate", "2026-11-29"))
                    .andExpect(status().isFound()).andReturn();
            assertThat(result.getResponse().getRedirectedUrl()).isEqualTo("/exchange-rates?date=2026-11-29");

            var failed = Jsoup.parse(mvc.perform(get(result.getResponse().getRedirectedUrl()).principal(() -> "owner-a")
                            .flashAttrs(result.getFlashMap())).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(failed.expectFirst("[role=status]").text()).contains("Не удалось обновить курсы за 2026-11-26");
            assertThat(failed.expectFirst("#fx-success").attr("datetime"))
                    .isEqualTo(successful.expectFirst("#fx-success").attr("datetime"));
            assertThat(failed.expectFirst("#fx-usd").text()).isEqualTo(successful.expectFirst("#fx-usd").text());
        }
    }

    @Test
    void unchangedMonthlyCurrencyRowsKeepTheirRevisionAndEditsKeepTheOtherCurrency() throws Exception {
        try (var app = start()) {
            var mvc = MockMvcBuilders.webAppContextSetup(app).build();
            String edit = "/months/2026-11?edit=true";
            submit(mvc, page(mvc, edit).expectFirst("#month-form"), Map.of("income-USD", "100", "income-EUR", "50"));
            Element saved = page(mvc, edit).expectFirst("#month-form");
            String revision = saved.expectFirst("[name=revision]").val();
            submit(mvc, saved, Map.of());
            Element reopened = page(mvc, edit).expectFirst("#month-form");
            assertThat(reopened.expectFirst("[name=revision]").val()).isEqualTo(revision);
            submit(mvc, reopened, Map.of("income-USD", "120"));
            Document month = page(mvc, edit);
            assertThat(month.expectFirst("#actual-income").text()).contains("15 800 ₽", "120 USD", "50 EUR");
            assertThat(month.expectFirst("[name=revision]").val()).isEqualTo(Long.toString(Long.parseLong(revision) + 1));
        }
    }

    @Test
    void historyAndReconciledCashUseStoredRatesAcrossEditsAndLaterMonths() throws Exception {
        try (var app = start()) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("INSERT INTO category_month (owner, period, category, plan, actual) VALUES ('owner-a','2026-11','food',90,0)").update();
            var mvc = MockMvcBuilders.webAppContextSetup(app).build();
            String history = "/history/2026-11";
            submit(mvc, page(mvc, history).expectFirst("#history-form"), Map.of("income-USD", "100", "amount-food-USD", "50"));
            var row = page(mvc, history).expectFirst("#row-food");
            assertThat(row.select(".saved-value").last().text()).contains("4 500 ₽", "50 USD");
            assertThat(row.expectFirst("[data-history-share=amount-food]").text()).isEqualTo("50 %");
            assertThat(row.expectFirst("[data-history-share=plan-food]").text()).isEqualTo("1 %");

            String march = "/months/2027-03";
            submit(mvc, page(mvc, march).expectFirst("#cash-reconciliation-form"),
                    Map.of("referenceDate", "2027-03-15", "cardBalance", "20000"));
            assertCash(mvc, march, "15 500 ₽", "20 000 ₽");
            submit(mvc, page(mvc, history).expectFirst("#history-form"), Map.of("amount-food-USD", "60",
                    "income-RUB", "10.50", "contributions-RUB", "1.25", "amount-food-RUB", "2.50"));
            assertCash(mvc, march, "15 500 ₽", "19 106,75 ₽");
            submit(mvc, page(mvc, "/months/2026-11?edit=true").expectFirst("#month-form"),
                    Map.of("income", "5", "income-USD", "101", "correctionDate", "2026-11-10"));
            assertCash(mvc, march, "15 405 ₽", "19 106,75 ₽");
            submit(mvc, page(mvc, "/months/2027-04?edit=true").expectFirst("#month-form"), Map.of("income-EUR", "2"));
            assertCash(mvc, "/months/2027-04", "15 405 ₽", "19 316,75 ₽");
        }
    }

    @Test
    void missingRatesAffectOnlyCashFiguresThatDependOnThem() throws Exception {
        try (var app = start()) {
            var mvc = MockMvcBuilders.webAppContextSetup(app).build();
            String october = "/months/2026-10?edit=true";
            submit(mvc, page(mvc, october).expectFirst("#month-form"), Map.of("income-USD", "100"));
            String march = "/months/2027-03";
            submit(mvc, page(mvc, march).expectFirst("#cash-reconciliation-form"),
                    Map.of("referenceDate", "2027-03-15", "cardBalance", "20000"));
            String missing = "Неполный итог в ₽ · нет курса";
            assertCash(mvc, march, missing, "20 000 ₽");
            submit(mvc, page(mvc, october).expectFirst("#month-form"), Map.of("income-USD", "110"));
            assertCash(mvc, march, missing, missing);
            submit(mvc, page(mvc, october).expectFirst("#month-form"), Map.of("income-USD", "100"));
            assertCash(mvc, march, missing, "20 000 ₽");
        }
    }

    @Test
    void lateOctoberRateDoesNotRepriceAnUnchangedOriginalOrMoveReconciledCash() throws Exception {
        try (var app = new SpringApplicationBuilder(FinanceLabApplication.class)
                .contextFactory(type -> new GenericWebApplicationContext(new MockServletContext()))
                .run("--spring.datasource.url=jdbc:sqlite:" + directory.resolve("pilot.sqlite"),
                        "--budget.pilot-password-hash=" + new BCryptPasswordEncoder().encode("test-pilot-password"),
                        "--budget.current-month=2027-03", "--budget.instrument-catalogue.synthetic=true",
                        "--spring.main.banner-mode=off", "--logging.level.root=WARN")) {
            var jdbc = app.getBean(JdbcClient.class);
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app).build();
            String october = "/months/2026-10?edit=true";
            String march = "/months/2027-03";
            submit(mvc, page(mvc, october).expectFirst("#month-form"), Map.of("income-USD", "100"));
            submit(mvc, page(mvc, march).expectFirst("#cash-reconciliation-form"),
                    Map.of("referenceDate", "2027-03-15", "cardBalance", "20000"));
            String missing = "Неполный итог в ₽ · нет курса";
            assertCash(mvc, march, missing, "20 000 ₽");

            jdbc.sql("INSERT INTO fx_publication VALUES ('2026-10-30','90','100')").update();
            var form = page(mvc, october).expectFirst("#month-form");
            String revision = form.expectFirst("[name=revision]").val();
            submit(mvc, form, Map.of("income-USD", "100.00"));
            assertThat(page(mvc, october).expectFirst("[name=revision]").val()).isEqualTo(revision);
            var history = page(mvc, "/history/2026-10").expectFirst("#history-form");
            var usd = history.expectFirst("[name=income-USD]");
            assertThat(usd.attr("data-rate")).isEqualTo("90");
            assertThat(usd.hasAttr("data-saved-rate")).isFalse();
            submit(mvc, history, Map.of());
            assertThat(page(mvc, october).expectFirst("#actual-income").text()).contains(missing, "100 USD");
            assertCash(mvc, march, missing, "20 000 ₽");
            assertThat(jdbc.sql("SELECT count(*) FROM cash_movement").query(Integer.class).single()).isZero();
            assertThat(jdbc.sql("SELECT count(*) FROM cash_unpriced_movement").query(Integer.class).single()).isOne();
        }
    }

    @Test
    void automaticEssentialPlanUsesCompleteOriginalsAndCountsLegacyRublesOnce() throws Exception {
        try (var app = start()) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("INSERT INTO planning_settings VALUES ('owner-a','2026-01',30000,'1/1',1)").update();
            jdbc.sql("""
                    INSERT INTO planning_category VALUES
                    ('owner-a','2026-01','food','Food','essential',1,'amount','500',500)
                    """).update();
            var mvc = MockMvcBuilders.webAppContextSetup(app).build();
            var plans = app.getBean(PlanStore.class);
            YearMonth march = YearMonth.of(2027, 3);
            String november = "/history/2026-11";
            submit(mvc, page(mvc, november).expectFirst("#history-form"), Map.of("amount-food-EUR", "120"));
            assertThat(plans.read("owner-a", march).draft().rows().getFirst().value()).isEqualTo("1000");

            submit(mvc, page(mvc, november).expectFirst("#history-form"),
                    Map.of("amount-food", "1200", "amount-food-USD", "40"));
            assertThat(plans.read("owner-a", march).draft().rows().getFirst().value()).isEqualTo("1400");

            // An incomplete October total must keep the last plan, even with known RUB spending.
            String october = "/history/2026-10";
            submit(mvc, page(mvc, october).expectFirst("#history-form"),
                    Map.of("amount-food", "1200", "amount-food-USD", "1"));
            assertThat(plans.read("owner-a", march).draft().rows().getFirst().value()).isEqualTo("1400");
            submit(mvc, page(mvc, october).expectFirst("#history-form"), Map.of("amount-food-USD", "0"));
            assertThat(plans.read("owner-a", march).draft().rows().getFirst().value()).isEqualTo("1500");
        }
    }

    private static Document page(MockMvc mvc, String path) throws Exception {
        return Jsoup.parse(mvc.perform(get(path).principal(() -> "owner-a")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static void submit(MockMvc mvc, Element form, Map<String, String> edits) throws Exception {
        var fields = new LinkedMultiValueMap<String, String>();
        for (var input : form.select("input[name]:not([disabled])")) fields.set(input.attr("name"), input.val());
        edits.forEach(fields::set);
        mvc.perform(post(form.attr("action")).principal(() -> "owner-a").params(fields)).andExpect(status().isFound());
    }

    private static void assertCash(MockMvc mvc, String path, String opening, String balance) throws Exception {
        var page = page(mvc, path);
        assertThat(page.expectFirst("#cash-opening").text()).isEqualTo(opening);
        assertThat(page.expectFirst("#cash-balance").text()).isEqualTo(balance);
    }

    private GenericWebApplicationContext start() {
        return start(null);
    }

    private GenericWebApplicationContext start(MoexQuotes provider) {
        return start(provider, null);
    }

    private GenericWebApplicationContext start(MoexQuotes provider, BudgetPeriod period) {
        var builder = new SpringApplicationBuilder(FinanceLabApplication.class).profiles("fixture")
                .contextFactory(webType -> new GenericWebApplicationContext(new MockServletContext()));
        if (period != null) {
            builder.initializers(context -> ((GenericWebApplicationContext) context).registerBean(
                    "testPeriod", BudgetPeriod.class, () -> period, definition -> definition.setPrimary(true)));
        }
        if (provider != null) {
            builder.initializers(context -> ((GenericWebApplicationContext) context).registerBean(
                    "testMoex", MoexQuotes.class, () -> provider, definition -> definition.setPrimary(true)));
        }
        return (GenericWebApplicationContext) builder.run(
                "--spring.datasource.url=jdbc:sqlite:" + directory.resolve("reporting.sqlite"),
                "--budget.owner-a-password=fixture-owner-a", "--budget.owner-b-password=fixture-owner-b",
                "--budget.current-month=2027-03", "--budget.instrument-catalogue.synthetic=" + (provider == null),
                "--spring.main.banner-mode=off", "--logging.level.root=WARN");
    }
}
