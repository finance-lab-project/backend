package org.financelab.budget;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.YearMonth;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class FxLanguageTest {
    @TempDir Path directory;

    @Test
    void languageSwitchRetainsTheValuationDateAndShowsStoredRatesInBothLanguages() throws Exception {
        try (var app = new SpringApplicationBuilder(FinanceLabApplication.class).profiles("fixture")
                .contextFactory(type -> new GenericWebApplicationContext(new MockServletContext()))
                .run("--spring.datasource.url=jdbc:sqlite:" + directory.resolve("fx-language.sqlite"),
                        "--budget.owner-a-password=fixture-owner-a", "--budget.owner-b-password=fixture-owner-b",
                        "--budget.current-month=2027-03", "--budget.instrument-catalogue.synthetic=true",
                        "--spring.main.banner-mode=off", "--logging.level.root=WARN")) {
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app).build();
            String path = "/exchange-rates?date=2026-11-29";
            Document ru = page(mvc, path);
            assertThat(ru.expectFirst("h1").text()).isEqualTo("Курсы валют");
            String screen = ru.expectFirst(".language-picker [name=screen]").val();
            assertThat(screen).isEqualTo(path);
            assertThat(changeLanguage(mvc, screen, "en")).isEqualTo(path);
            assertThat(changeLanguage(mvc, "/exchange-rates?date=2026-02-30", "en")).isEqualTo("/exchange-rates");
            assertThat(changeLanguage(mvc, "/exchange-rates?year=2026", "en")).isEqualTo("/exchange-rates");
            Document en = page(mvc, path);
            assertThat(en.expectFirst("html").attr("lang")).isEqualTo("en");
            assertThat(en.expectFirst("h1").text()).isEqualTo("Exchange rates");
            assertThat(en.expectFirst("[name=date]").val()).isEqualTo("2026-11-29");
            assertThat(en.expectFirst("#fx-no-success").text()).isEqualTo("No successful refresh yet.");
            String quote = en.expectFirst("#fx-usd").text();
            assertThat(quote).contains("90 ₽", "Synthetic Bank of Russia data", "November 27, 2026");

            var success = mvc.perform(post("/exchange-rates").principal(() -> "owner-a").param("date", "2026-11-29"))
                    .andExpect(status().isFound()).andReturn();
            var fresh = Jsoup.parse(mvc.perform(get(path).principal(() -> "owner-a").flashAttrs(success.getFlashMap()))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(fresh.expectFirst("[role=status]").text()).isEqualTo("Exchange rates updated.");
            String time = fresh.expectFirst("#fx-success").attr("datetime");
            assertThat(time).isNotBlank();
            var failure = mvc.perform(post("/exchange-rates").principal(() -> "owner-a").param("date", "2026-11-26")
                    .param("displayedDate", "2026-11-29")).andExpect(status().isFound()).andReturn();
            assertThat(failure.getResponse().getRedirectedUrl()).isEqualTo(path);
            var failed = Jsoup.parse(mvc.perform(get(path).principal(() -> "owner-a").flashAttrs(failure.getFlashMap()))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(failed.expectFirst("[role=status]").text()).contains("Could not refresh rates for November 26, 2026");
            assertThat(failed.expectFirst("#fx-usd").text()).isEqualTo(quote);
            assertThat(failed.expectFirst("#fx-success").attr("datetime")).isEqualTo(time);

            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("INSERT INTO budget_actual_fx VALUES ('owner-a','2026-10','income','USD','123.40',NULL,NULL,NULL)").update();
            var monthly = page(mvc, "/months/2026-10?edit=true");
            assertThat(monthly.expectFirst("#actual-income").text()).contains("Incomplete RUB total", "123.40 USD");
            assertThat(monthly.expectFirst("[name=income-USD]").val()).isEqualTo("123.40");
            var investments = app.getBean(InvestmentStore.class);
            investments.addAccount("owner-a", "FX Контроль");
            long account = investments.read("owner-a", YearMonth.of(2026, 11)).stream()
                    .filter(row -> row.name().equals("FX Контроль")).findFirst().orElseThrow().id();
            String accountPath = "/investments/2026-11/accounts/" + account;
            mvc.perform(post(accountPath).principal(() -> "owner-a")
                    .param("closingValue-USD", "100.00").param("creditedIncome", "0")).andExpect(status().isFound());
            mvc.perform(post(accountPath + "/ledger").principal(() -> "owner-a").param("date", "2026-11-27")
                    .param("type", "TRANSFER_IN").param("currency", "USD").param("amount", "100")
                    .param("exchangeRate", "80.50")).andExpect(status().isFound());
            mvc.perform(post("/fire/accounts").principal(() -> "owner-a").param("accountIds", Long.toString(account)))
                    .andExpect(status().isFound());
            for (String report : new String[]{"/investments/2026-11", "/fire"}) {
                Document doc = page(mvc, report);
                assertThat(doc.text()).contains("FX Контроль");
                var valuations = doc.expectFirst(".account-valuations");
                assertThat(valuations.select("dt").eachText())
                        .anyMatch(text -> text.startsWith("Closing balance · "))
                        .anyMatch(text -> text.startsWith("Market value from transactions · "));
                assertThat(valuations.expectFirst("[data-closing-rub]").text().replaceAll("[^0-9]", "")).isEqualTo("9000");
                assertThat(valuations.text()).contains("100.00 USD");
            }
            var ledger = page(mvc, accountPath + "/ledger");
            assertThat(ledger.expectFirst("[data-historical-rub]").text())
                    .contains("80.5 ₽", "Manual exchange rate", "November 27, 2026");
            assertThat(ledger.expectFirst("[name=exchangeRate]").parent().text()).contains("Actual exchange rate");
            assertThat(changeLanguage(mvc, path, "ru")).isEqualTo(path);
            assertThat(page(mvc, path).expectFirst("#fx-usd").text()).contains("90 ₽", "Синтетические данные ЦБ РФ", "2026-11-27");
            assertThat(page(mvc, "/months/2026-10").expectFirst("#actual-income").text())
                    .contains("Неполный итог в ₽ · нет курса", "123.40 USD");
        }
    }

    private static String changeLanguage(MockMvc mvc, String destination, String language) throws Exception {
        return mvc.perform(post("/language").principal(() -> "owner-a").param("screen", destination)
                .param("language", language)).andExpect(status().isSeeOther()).andReturn().getResponse().getHeader("Location");
    }

    private static Document page(MockMvc mvc, String path) throws Exception {
        return Jsoup.parse(mvc.perform(get(path).principal(() -> "owner-a")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }
}
