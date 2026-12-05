package org.financelab.budget;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.ui.ExtendedModelMap;
import org.springframework.web.context.support.GenericWebApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class InvestmentLedgerTest {
    @TempDir Path directory;

    @Test
    void ownerImportUsesConfiguredCatalogueAndPreservesAsOfHoldings() throws Exception {
        Path catalogue = directory.resolve("instruments.tsv");
        Files.writeString(catalogue, """
                SYN-A\tXX0000000017
                SYN-X\tXX0000000025
                SYN-X\tXX0000000033
                """);
        try (var app = start(false, catalogue.toString())) {
            String owner = "owner-a";
            YearMonth sellMonth = YearMonth.of(2026, 11);
            YearMonth buyMonth = sellMonth.minusMonths(1);
            var accounts = app.getBean(InvestmentStore.class);
            accounts.addAccount(owner, "Synthetic brokerage");
            long id = accounts.read(owner, sellMonth).getFirst().id();
            String importPath = "/investments/" + sellMonth + "/accounts/" + id + "/ledger/import";
            String excluded = "other\t2026-11-21\tBUY\tSYN-X\t3\t90\tRUB";
            var mvc = mvc(app);
            for (String row : List.of("buy\t2026-10-10\tBUY\tsyn-a\t2\t100\tRUB",
                    "sell\t2026-11-20\tSELL\tXX0000000017\t1\t120\tRUB", excluded)) {
                mvc.perform(post(importPath).principal(() -> owner).param("row", row))
                        .andExpect(status().isFound());
            }

            var ledger = app.getBean(InvestmentLedger.class);
            assertThat(ledger.importedTrades(owner, id)).extracting(InvestmentLedger.ImportedTrade::reason)
                    .containsExactly("ambiguous", "accepted", "accepted");
            assertThat(ledger.importedTrades(owner, id).getFirst().sourceRow()).isEqualTo(excluded);
            assertThat(ledger.read(owner, id)).hasSize(2);
            assertThat(ledger.read(owner, id).getFirst().cashChange()).isEqualTo("120");
            var valuations = new MarketValuations(true, app.getEnvironment(), app.getBean(MoexQuotes.class));
            var overview = new InvestmentOverview(ledger, valuations, app.getBean(BudgetPeriod.class));
            assertThat(overview.forMonth(owner, id, buyMonth).holdings())
                    .extracting(MarketValuations.Position::instrument, MarketValuations.Position::units)
                    .containsExactly(tuple("XX0000000017", "2"));
            assertThat(overview.forMonth(owner, id, sellMonth).holdings())
                    .extracting(MarketValuations.Position::instrument, MarketValuations.Position::units)
                    .containsExactly(tuple("XX0000000017", "1"));
        }
    }

    @Test
    void manualTradeSurvivesRestartAndEditUpdatesOnlyItsOwnRow() throws Exception {
        long accountId;
        String path;
        InvestmentLedger.Entry transfer;
        InvestmentLedger.Entry purchase;
        try (var app = start()) {
            var accounts = app.getBean(InvestmentStore.class);
            accounts.addAccount("owner-a", "Synthetic brokerage");
            accountId = accounts.read("owner-a", YearMonth.of(2026, 11)).getFirst().id();
            path = "/investments/2026-11/accounts/" + accountId + "/ledger";

            var mvc = mvc(app);
            mvc.perform(post(path).principal(() -> "owner-a")
                    .param("date", "2026-11-28").param("type", "TRANSFER_IN")
                    .param("currency", "RUB").param("amount", "10000"))
                    .andExpect(status().isFound());
            mvc.perform(post(path).principal(() -> "owner-a")
                    .param("date", "2026-11-29").param("type", "BUY")
                    .param("currency", "RUB").param("instrument", "TEST-A")
                    .param("units", "2").param("unitPrice", "3000").param("fee", "20"))
                    .andExpect(status().isFound());
            var entries = app.getBean(InvestmentLedger.class).read("owner-a", accountId);
            assertThat(entries).hasSize(2);
            purchase = entries.getFirst();
            transfer = entries.getLast();
            assertThat(purchase).isEqualTo(new InvestmentLedger.Entry(purchase.id(), "2026-11-29",
                    InvestmentLedger.Type.BUY, "TEST-A", "2", "3000", "", "RUB", "20"));
            assertThat(transfer).isEqualTo(new InvestmentLedger.Entry(transfer.id(), "2026-11-28",
                    InvestmentLedger.Type.TRANSFER_IN, "", "", "", "10000", "RUB", ""));
        }

        try (var app = start()) {
            var mvc = mvc(app);
            var ledger = app.getBean(InvestmentLedger.class);
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("CREATE TABLE ledger_update_log (entry_id INTEGER NOT NULL)").update();
            jdbc.sql("""
                    CREATE TRIGGER count_ledger_updates AFTER UPDATE ON investment_transaction
                    BEGIN INSERT INTO ledger_update_log VALUES (NEW.id); END
                    """).update();
            assertThat(ledger.read("owner-a", accountId)).containsExactly(purchase, transfer);
            mvc.perform(get(path).principal(() -> "owner-a")).andExpect(status().isOk());
            mvc.perform(get(path).principal(() -> "owner-b")).andExpect(status().isNotFound());
            mvc.perform(post(path).principal(() -> "owner-b")
                    .param("date", "2026-11-28").param("type", "TRANSFER_IN")
                    .param("currency", "RUB").param("amount", "10")).andExpect(status().isNotFound());

            String edit = path + "/" + purchase.id();
            mvc.perform(post(edit).principal(() -> "owner-a")
                    .param("date", "2026-11-31").param("type", "BUY")
                    .param("currency", "RUB").param("instrument", "TEST-A")
                    .param("units", "1").param("unitPrice", "3000").param("fee", "20"))
                    .andExpect(status().is(422));
            assertThat(ledger.read("owner-a", accountId)).containsExactly(purchase, transfer);
            mvc.perform(post(edit).principal(() -> "owner-b")).andExpect(status().isNotFound());
            var accounts = app.getBean(InvestmentStore.class);
            accounts.addAccount("owner-b", "Second brokerage");
            long otherId = accounts.read("owner-b", YearMonth.of(2026, 11)).getFirst().id();
            mvc.perform(post("/investments/2026-11/accounts/" + otherId + "/ledger/" + purchase.id())
                    .principal(() -> "owner-b").param("date", "2026-11-29").param("type", "BUY")
                    .param("currency", "RUB").param("instrument", "TEST-A")
                    .param("units", "1").param("unitPrice", "3000").param("fee", "20"))
                    .andExpect(status().isNotFound());

            mvc.perform(post(edit).principal(() -> "owner-a")
                    .param("date", "2026-11-29").param("type", "BUY")
                    .param("currency", "RUB").param("instrument", "TEST-A")
                    .param("units", "1").param("unitPrice", "3000").param("fee", "20"))
                    .andExpect(status().isFound());
            var edited = ledger.read("owner-a", accountId);
            assertThat(edited).containsExactly(new InvestmentLedger.Entry(purchase.id(), "2026-11-29",
                    InvestmentLedger.Type.BUY, "TEST-A", "1", "3000", "", "RUB", "20"), transfer);
            assertThat(edited.getFirst().cashChange()).isEqualTo("-3020");
            assertThat(jdbc.sql("SELECT entry_id FROM ledger_update_log").query(Long.class).list())
                    .containsExactly(purchase.id());

            mvc.perform(post(path).principal(() -> "owner-a")
                    .param("date", "2026-11-30").param("type", "SELL")
                    .param("currency", "USD").param("instrument", "TEST-A")
                    .param("units", "0.125").param("unitPrice", "32.50").param("fee", "0.01"))
                    .andExpect(status().isFound());
            var sale = ledger.read("owner-a", accountId).getFirst();
            assertThat(sale.currency()).isEqualTo("USD");
            assertThat(sale.unitPrice()).isEqualTo("32.50");
            assertThat(sale.cashChange()).isEqualTo("4.0525");
        }
    }

    @Test
    void selectedCatalogueIdentifierReopensAfterRestartWithoutCatalogue() throws Exception {
        long accountId;
        String path;
        String selectedIsin;
        try (var app = start(true)) {
            var accounts = app.getBean(InvestmentStore.class);
            accounts.addAccount("owner-a", "Synthetic brokerage");
            accountId = accounts.read("owner-a", YearMonth.of(2026, 11)).getFirst().id();
            path = "/investments/2026-11/accounts/" + accountId + "/ledger";
            var mvc = mvc(app);
            mvc.perform(get(path + "/instruments").principal(() -> "owner-a").param("q", "север"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(2))
                    .andExpect(jsonPath("$[0].type").value("Акция"))
                    .andExpect(jsonPath("$[1].type").value("Облигация"))
                    .andExpect(jsonPath("$[1].isin").value("XX0000000025"));
            mvc.perform(get(path + "/instruments").principal(() -> "owner-b").param("q", "север"))
                    .andExpect(status().isNotFound());
            selectedIsin = "XX0000000025";
            mvc.perform(post(path).principal(() -> "owner-a")
                    .param("date", "2026-11-29").param("type", "BUY")
                    .param("currency", "RUB").param("instrument", selectedIsin)
                    .param("units", "2").param("unitPrice", "3000"))
                    .andExpect(status().isFound());
        }

        try (var app = start(false)) {
            var mvc = mvc(app);
            mvc.perform(get(path + "/instruments").principal(() -> "owner-a").param("q", selectedIsin))
                    .andExpect(status().isServiceUnavailable());
            var ledger = app.getBean(InvestmentLedger.class);
            var purchase = ledger.read("owner-a", accountId).getFirst();
            assertThat(purchase.instrument()).isEqualTo(selectedIsin);
            mvc.perform(get(path).principal(() -> "owner-a"))
                    .andExpect(status().isOk())
                    .andExpect(model().attribute("entries", List.of(purchase)));
            mvc.perform(post(path).principal(() -> "owner-a")
                    .param("date", "2026-11-30").param("type", "BUY")
                    .param("currency", "RUB").param("instrument", "MANUAL")
                    .param("units", "1").param("unitPrice", "100"))
                    .andExpect(status().isFound());
            assertThat(ledger.read("owner-a", accountId)).extracting(InvestmentLedger.Entry::instrument)
                    .containsExactly("MANUAL", selectedIsin);
        }
    }

    @Test
    void legacySnapshotAndOpeningReconcileWithLedgerAfterMigrationAndReopen() throws Exception {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("ledger.sqlite"));
        new ResourceDatabasePopulator(new ClassPathResource("sql/pilot-v0.4.0.sql")).execute(source);
        JdbcClient.create(source).sql("UPDATE investment_account SET owner = 'owner-a' WHERE id = 42").update();
        String path = "/investments/2027-03/accounts/42/ledger";
        try (var app = start()) {
            var mvc = mvc(app);
            mvc.perform(post(path).principal(() -> "owner-a").param("date", "2027-02-28")
                    .param("type", "COUPON").param("currency", "RUB").param("amount", "800"))
                    .andExpect(status().isFound());
            var february = YearMonth.of(2027, 2);
            assertThat(app.getBean(InvestmentLedger.class).income("owner-a", february, february))
                    .containsEntry(new InvestmentLedger.IncomeKey(42, february), new InvestmentLedger.Payout(BigDecimal.valueOf(800)));
            mvc.perform(get("/investments/2027-02").principal(() -> "owner-a"))
                    .andExpect(status().isOk())
                    .andExpect(model().attribute("portfolioIncome", BigDecimal.valueOf(1200)));
            assertThat(app.getBean(InvestmentStore.class).read("owner-a", february).getFirst().income())
                    .isEqualTo(BigDecimal.valueOf(1200));
            assertThat(app.getBean(FireStore.class).incomeHistory("owner-a", february).getFirst().credited())
                    .isEqualTo(BigDecimal.valueOf(1200));
            mvc.perform(post(path + "/opening").principal(() -> "owner-b")
                    .param("openingDate", "2027-03-01").param("openingValue", "250000"))
                    .andExpect(status().isNotFound());
            mvc.perform(post(path + "/opening").principal(() -> "owner-a")
                    .param("openingDate", "2027-02-29").param("openingValue", "250000"))
                    .andExpect(status().is(422));
            mvc.perform(post(path + "/opening").principal(() -> "owner-a")
                    .param("openingDate", "2027-03-01").param("openingValue", "250000"))
                    .andExpect(status().isFound());
            for (String date : List.of("2027-03-01", "2027-03-02")) {
                mvc.perform(post(path).principal(() -> "owner-a").param("date", date)
                        .param("type", "COUPON").param("currency", "RUB").param("amount", "1200"))
                        .andExpect(status().isFound());
            }
            mvc.perform(post(path).principal(() -> "owner-a").param("date", "2027-03-02")
                    .param("type", "BUY").param("currency", "RUB")
                    .param("instrument", "TEST-A").param("units", "1").param("unitPrice", "1200"))
                    .andExpect(status().isFound());
            mvc.perform(post(path).principal(() -> "owner-a").param("date", "2027-03-03")
                    .param("type", "TRANSFER_IN").param("currency", "RUB").param("amount", "9000"))
                    .andExpect(status().isFound());
        }

        try (var app = start()) {
            var february = YearMonth.of(2027, 2);
            var march = february.plusMonths(1);
            var accounts = app.getBean(InvestmentStore.class);
            var ledger = app.getBean(InvestmentLedger.class);
            var fire = app.getBean(FireStore.class);
            assertThat(ledger.opening("owner-a", 42))
                    .contains(new InvestmentLedger.Opening(LocalDate.of(2027, 3, 1), 250_000));
            assertThat(ledger.read("owner-a", 42)).extracting(InvestmentLedger.Entry::date)
                    .containsExactly("2027-03-03", "2027-03-02", "2027-03-02", "2027-03-01", "2027-02-28");
            var legacy = accounts.read("owner-a", february).getFirst();
            assertThat(legacy.figures()).isEqualTo(new InvestmentStore.Figures(250_000, 1200));
            assertThat(legacy.income()).isEqualTo(BigDecimal.valueOf(1200));
            var transition = accounts.read("owner-a", march).getFirst();
            assertThat(transition.figures()).isNull();
            assertThat(transition.value()).isEqualTo(250_000L);
            assertThat(transition.previousValue()).isEqualTo(250_000L);
            assertThat(transition.income()).isEqualTo(BigDecimal.valueOf(1200));
            mvc(app).perform(get("/investments/2027-03").principal(() -> "owner-a"))
                    .andExpect(status().isOk())
                    .andExpect(model().attribute("portfolioValue", ExchangeRates.money(BigDecimal.valueOf(250_000))))
                    .andExpect(model().attribute("portfolioIncome", BigDecimal.valueOf(1200)));
            assertThat(fire.accounts("owner-a")).containsExactly(
                    new FireStore.Account(42, legacy.name(), true, march, 250_000L, "2027-03-01"));
            assertThat(fire.incomeHistory("owner-a", march)).containsExactly(
                    new FireStore.AccountIncome(february, legacy.name(), new InvestmentLedger.Payout(BigDecimal.valueOf(1200)), true),
                    new FireStore.AccountIncome(march, legacy.name(), new InvestmentLedger.Payout(BigDecimal.valueOf(1200)), false));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"2027-02", "2027-03"})
    void payoutCountsOnceButOnlyTheSnapshotCompletesItsMonth(String period) throws Exception {
        YearMonth month = YearMonth.parse(period);
        try (var app = start()) {
            var accounts = app.getBean(InvestmentStore.class);
            accounts.addAccount("owner-a", "Synthetic brokerage");
            long id = accounts.read("owner-a", month).getFirst().id();
            var fire = app.getBean(FireStore.class);
            fire.saveAccounts("owner-a", List.of(id));
            fire.saveGoal("owner-a", "income", 1000);
            var mvc = mvc(app);
            String accountPath = "/investments/" + month + "/accounts/" + id;
            String path = accountPath + "/ledger";
            mvc.perform(post(path + "/opening").principal(() -> "owner-a")
                    .param("openingDate", "2027-02-15").param("openingValue", "52000"))
                    .andExpect(status().isFound());
            mvc.perform(post(path).principal(() -> "owner-a").param("date", month.atDay(16).toString())
                    .param("type", "COUPON").param("currency", "RUB").param("amount", "300"))
                    .andExpect(status().isFound());

            var controller = new FireController(fire, new BudgetPeriod(month.plusMonths(1).toString()),
                    app.getBean(CurrencyBalances.class));
            var partial = new ExtendedModelMap();
            controller.fire(() -> "owner-a", partial);
            assertThat(partial.get("incomeTotal")).isEqualTo(BigDecimal.valueOf(300));
            assertThat(partial).doesNotContainKeys("incomeAverage", "incomePercentage");
            assertThat(partial.get("incomeGaps")).isEqualTo(List.of(
                    new FireController.IncomeGap(month, BudgetPeriod.title(month), List.of("Synthetic brokerage"))));

            mvc.perform(post(accountPath).principal(() -> "owner-a")
                    .param("closingValue", "53000").param("creditedIncome", "325"))
                    .andExpect(status().isFound());
            var complete = new ExtendedModelMap();
            controller.fire(() -> "owner-a", complete);
            assertThat(complete.get("incomeTotal")).isEqualTo(BigDecimal.valueOf(325));
            assertThat(complete.get("incomeAverage")).isEqualTo(BigDecimal.valueOf(325));
            assertThat(complete.get("incomePercentage")).isEqualTo("32,5");
            assertThat(complete.get("incomeGaps")).isEqualTo(List.of());
        }
    }

    private GenericWebApplicationContext start() {
        return start(false);
    }

    private GenericWebApplicationContext start(boolean syntheticCatalogue) {
        return start(syntheticCatalogue, "");
    }

    private GenericWebApplicationContext start(boolean syntheticCatalogue, String catalogueFile) {
        return (GenericWebApplicationContext) new SpringApplicationBuilder(FinanceLabApplication.class)
                .profiles("fixture").contextFactory(webType -> new GenericWebApplicationContext(new MockServletContext()))
                .run("--spring.datasource.url=jdbc:sqlite:" + directory.resolve("ledger.sqlite"),
                        "--budget.owner-a-password=fixture-owner-a", "--budget.owner-b-password=fixture-owner-b",
                        "--budget.instrument-catalogue.synthetic=" + syntheticCatalogue,
                        "--BUDGET_TRADE_IMPORT_CATALOGUE_FILE=" + catalogueFile,
                        "--spring.main.banner-mode=off", "--logging.level.root=WARN");
    }

    private static MockMvc mvc(GenericWebApplicationContext app) {
        return MockMvcBuilders.webAppContextSetup(app).build();
    }
}
