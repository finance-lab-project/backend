package org.financelab.budget;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.GenericWebApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ExchangeRatesTest {
    private static final LocalDate FRIDAY = LocalDate.parse("2026-11-27");
    private static final LocalDate SUNDAY = FRIDAY.plusDays(2);
    private static final LocalDate MONDAY = SUNDAY.plusDays(1);
    private static final Clock FIRST_REFRESH = Clock.fixed(Instant.parse("2026-11-29T10:00:00Z"), ZoneOffset.UTC);
    private static final Clock NEXT_REFRESH = Clock.offset(FIRST_REFRESH, Duration.ofDays(1));

    @TempDir Path directory;

    @Test
    void normalizesCbrNominalAndRetainsThePublicationDate() throws Exception {
        var publication = CbrRateProvider.parse("""
                <ValCurs Date="27.11.2026">
                    <Valute><CharCode>USD</CharCode><Nominal>100</Nominal><Value>9000,0000</Value></Valute>
                    <Valute><CharCode>EUR</CharCode><Nominal>10</Nominal><Value>1000,0000</Value></Valute>
                </ValCurs>
                """.getBytes(StandardCharsets.UTF_8));
        assertThat(publication.date()).isEqualTo(LocalDate.parse("2026-11-27"));
        assertThat(publication.usd()).isEqualByComparingTo("90");
        assertThat(publication.eur()).isEqualByComparingTo("100");
    }

    @Test
    void cacheUsesTheLatestPriorPublicationAndRetainsItAfterAProviderFailure() {
        try (var app = start()) {
            var rates = app.getBean(ExchangeRates.class);
            assertThat(rates.lastSuccess()).isNull();
            assertThat(rates.applicable("USD", SUNDAY)).isNull();
            assertThat(rates.refresh(SUNDAY, FIRST_REFRESH)).isTrue();
            var first = new ExchangeRates.Refresh(FRIDAY, FIRST_REFRESH.instant());
            assertThat(rates.lastSuccess()).isEqualTo(first);
            var sundayUsd = rates.applicable("USD", SUNDAY);
            assertThat(sundayUsd.effectiveDate()).isEqualTo(FRIDAY);
            assertThat(sundayUsd.convert(new BigDecimal("100.23"))).isEqualByComparingTo("9020.70");
            assertThat(rates.applicable("EUR", FRIDAY).rublesPerUnit()).isEqualByComparingTo("100");
            assertThat(rates.applicable("USD", FRIDAY.minusDays(1))).isNull();

            assertThat(rates.refresh(MONDAY, NEXT_REFRESH)).isTrue();
            assertThat(rates.applicable("USD", SUNDAY)).isEqualTo(sundayUsd);
            var tuesday = MONDAY.plusDays(1);
            assertThat(rates.refresh(tuesday, Clock.offset(NEXT_REFRESH, Duration.ofDays(1)))).isFalse();
            assertThat(rates.lastSuccess()).isEqualTo(new ExchangeRates.Refresh(MONDAY, NEXT_REFRESH.instant()));
            assertThat(rates.applicable("USD", tuesday).effectiveDate()).isEqualTo(MONDAY);
            assertThat(rates.applicable("USD", tuesday).rublesPerUnit()).isEqualByComparingTo("95");
        }
    }

    @Test
    void rejectedRefreshRecordRollsBackThePublicationAndReportsFailureToThePage() throws Exception {
        try (var app = start()) {
            var rates = app.getBean(ExchangeRates.class);
            assertThat(rates.refresh(SUNDAY, FIRST_REFRESH)).isTrue();
            var usd = rates.applicable("USD", SUNDAY);
            var eur = rates.applicable("EUR", SUNDAY);
            var success = rates.lastSuccess();
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("""
                    CREATE TRIGGER reject_refresh BEFORE INSERT ON fx_refresh
                    BEGIN SELECT RAISE(ABORT, 'refused refresh record'); END
                    """).update();

            MockMvcBuilders.webAppContextSetup(app).build()
                    .perform(post("/exchange-rates").param("date", MONDAY.toString())
                            .param("displayedDate", SUNDAY.toString()))
                    .andExpect(status().isFound())
                    .andExpect(redirectedUrl("/exchange-rates?date=" + SUNDAY))
                    .andExpect(flash().attribute("refreshMessage",
                            "Не удалось обновить курсы за " + MONDAY + ". Показаны прежние данные."));
            assertThat(rates.lastSuccess()).isEqualTo(success);
            assertThat(rates.applicable("USD", MONDAY)).isEqualTo(usd);
            assertThat(rates.applicable("EUR", MONDAY)).isEqualTo(eur);

            jdbc.sql("DROP TRIGGER reject_refresh").update();
            assertThat(rates.refresh(MONDAY, NEXT_REFRESH)).isTrue();
            assertThat(rates.lastSuccess()).isEqualTo(new ExchangeRates.Refresh(MONDAY, NEXT_REFRESH.instant()));
        }
    }

    private GenericWebApplicationContext start() {
        var publications = Map.of(
                SUNDAY, new ExchangeRates.Publication(FRIDAY, new BigDecimal("90"), new BigDecimal("100")),
                MONDAY, new ExchangeRates.Publication(MONDAY, new BigDecimal("95"), new BigDecimal("105")));
        return (GenericWebApplicationContext) new SpringApplicationBuilder(FinanceLabApplication.class)
                .contextFactory(webType -> new GenericWebApplicationContext(new MockServletContext()))
                .initializers(context -> {
                    var web = (GenericWebApplicationContext) context;
                    web.registerBean("testCbr", CbrRateProvider.class, () -> new CbrRateProvider() {
                        @Override
                        ExchangeRates.Publication fetch(LocalDate date) throws IOException {
                            var publication = publications.get(date);
                            if (publication == null) throw new IOException("Publication unavailable");
                            return publication;
                        }
                    }, definition -> definition.setPrimary(true));
                })
                .run("--spring.datasource.url=jdbc:sqlite:" + directory.resolve("rates.sqlite"),
                        "--budget.pilot-password-hash=$2a$10$" + "a".repeat(53),
                        "--budget.current-month=2026-11",
                        "--spring.main.banner-mode=off", "--logging.level.root=WARN");
    }
}
