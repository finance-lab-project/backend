package org.financelab.budget;

import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.assertThat;

class BudgetIncomeApiTest {
    private static final String API = "/api/v1/budget/income";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void incomeUsesTheSessionAndPreservesUnknownAndZero(@TempDir Path temp) throws Exception {
        try (var app = new SpringApplicationBuilder(FinanceLabApplication.class).profiles("demo")
                .run("--budget.current-month=2027-03", "--server.port=0", "--server.address=127.0.0.1",
                        "--spring.datasource.url=jdbc:sqlite:" + temp.resolve("budget.sqlite"),
                        "--budget.owner-a-password=fixture-owner-a", "--budget.owner-b-password=fixture-owner-b")) {
            assertThat(new MarchBudgetTest.Browser(app).get(API).status()).isEqualTo(302);
            var a = MarchBudgetTest.signedIn(app, "owner-a");
            var b = MarchBudgetTest.signedIn(app, "owner-b");
            JsonNode initial = read(a, API);
            assertThat(initial.size()).isEqualTo(4);
            assertThat(initial.get("period").asString()).isEqualTo("2027-03");
            assertThat(initial.get("currency").asString()).isEqualTo("RUB");
            assertThat(initial.get("actualIncome").asString()).isEqualTo("50000.00");
            assertThat(a.get(API + "?month=2027-13").status()).isEqualTo(400);
            var missing = read(a, API + "?month=2034-01");
            assertThat(missing.get("incomeRecorded").asBoolean()).isFalse();
            assertThat(missing.get("actualIncome").isNull()).isTrue();
            var page = a.get("/months/2027-03?edit=true").html();
            assertThat(a.save(page, Map.of("income", "0")).status()).isEqualTo(302);
            var zero = read(a, API);
            assertThat(zero.get("incomeRecorded").asBoolean()).isTrue();
            assertThat(zero.get("actualIncome").asString()).isEqualTo("0.00");
            assertThat(read(b, API).get("actualIncome").asString()).isEqualTo("50000.00");
            app.getBean(JdbcClient.class).sql("""
                    INSERT INTO budget_actual_fx(owner,period,field,currency,amount)
                    VALUES ('owner-a','2027-03','income','USD','1.00')
                    """).update();
            assertThat(read(a, API).get("actualIncome").isNull()).isTrue();
            app.getBean(JdbcClient.class).sql("""
                    UPDATE budget_actual_fx SET rate='83.45', effective_date='2027-02-28', source='synthetic'
                    WHERE owner='owner-a' AND period='2027-03' AND field='income' AND currency='USD'
                    """).update();
            assertThat(read(a, API).get("actualIncome").asString()).isEqualTo("83.45");
            assertThat(read(b, API).get("actualIncome").asString()).isEqualTo("50000.00");
        }
    }

    private static JsonNode read(MarchBudgetTest.Browser browser, String path) throws Exception {
        var page = browser.get(path);
        assertThat(page.status()).isEqualTo(200);
        return JSON.readTree(page.html().body().text());
    }
}
