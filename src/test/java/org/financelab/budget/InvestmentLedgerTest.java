package org.financelab.budget;

import java.nio.file.Path;
import java.time.YearMonth;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.GenericWebApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class InvestmentLedgerTest {
    @TempDir Path directory;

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

    private GenericWebApplicationContext start() {
        return start(false);
    }

    private GenericWebApplicationContext start(boolean syntheticCatalogue) {
        return (GenericWebApplicationContext) new SpringApplicationBuilder(FinanceLabApplication.class)
                .profiles("fixture").contextFactory(webType -> new GenericWebApplicationContext(new MockServletContext()))
                .run("--spring.datasource.url=jdbc:sqlite:" + directory.resolve("ledger.sqlite"),
                        "--budget.owner-a-password=fixture-owner-a", "--budget.owner-b-password=fixture-owner-b",
                        "--budget.instrument-catalogue.synthetic=" + syntheticCatalogue,
                        "--spring.main.banner-mode=off", "--logging.level.root=WARN");
    }

    private static MockMvc mvc(GenericWebApplicationContext app) {
        return MockMvcBuilders.webAppContextSetup(app).build();
    }
}
