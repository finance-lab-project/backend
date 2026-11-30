package org.financelab.budget;

import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.YearMonth;
import java.util.Map;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CurrencyReportingTest {
    @TempDir Path directory;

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
        return (GenericWebApplicationContext) new SpringApplicationBuilder(FinanceLabApplication.class).profiles("fixture")
                .contextFactory(webType -> new GenericWebApplicationContext(new MockServletContext()))
                .run("--spring.datasource.url=jdbc:sqlite:" + directory.resolve("reporting.sqlite"),
                        "--budget.owner-a-password=fixture-owner-a", "--budget.owner-b-password=fixture-owner-b",
                        "--budget.current-month=2027-03", "--budget.instrument-catalogue.synthetic=true",
                        "--spring.main.banner-mode=off", "--logging.level.root=WARN");
    }
}
