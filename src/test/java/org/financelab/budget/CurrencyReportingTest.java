package org.financelab.budget;

import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.GenericWebApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CurrencyReportingTest {
    @TempDir Path directory;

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

    private GenericWebApplicationContext start() {
        return (GenericWebApplicationContext) new SpringApplicationBuilder(FinanceLabApplication.class).profiles("fixture")
                .contextFactory(webType -> new GenericWebApplicationContext(new MockServletContext()))
                .run("--spring.datasource.url=jdbc:sqlite:" + directory.resolve("reporting.sqlite"),
                        "--budget.owner-a-password=fixture-owner-a", "--budget.owner-b-password=fixture-owner-b",
                        "--budget.current-month=2027-03", "--budget.instrument-catalogue.synthetic=true",
                        "--spring.main.banner-mode=off", "--logging.level.root=WARN");
    }
}
