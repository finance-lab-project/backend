package org.financelab.budget;

import java.nio.file.Path;
import java.time.YearMonth;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.assertThat;

class BudgetCategoriesApiTest {
    private static final String API = "/api/v1/budget/categories";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void distinguishesUnknownFromRecordedZeroAndScopesEveryReadToTheSession(@TempDir Path temp) throws Exception {
        try (var app = application(temp, "2027-03")) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("INSERT INTO category VALUES ('groceries', 'Groceries', 100)").update();
            jdbc.sql("""
                    INSERT INTO category_month VALUES
                        ('owner-a', '2027-03', 'groceries', 18000, 16500, 1),
                        ('owner-b', '2027-03', 'groceries', 18000, 16500, 1),
                        ('owner-b', '2027-02', 'groceries', 800, 800, 1)
                    """).update();
            assertThat(new MarchBudgetTest.Browser(app).get(API).status()).isEqualTo(302);
            var a = MarchBudgetTest.signedIn(app, "owner-a");
            var b = MarchBudgetTest.signedIn(app, "owner-b");
            assertThat(a.get(API + "?month=2027-13").status()).isEqualTo(400);
            var missing = category(a, "?owner=owner-b");
            var known = category(b, "?month=2027-03");
            for (var row : new JsonNode[]{missing, known}) {
                assertThat(row.get("planned").asString()).isEqualTo("18000.00");
                assertThat(row.get("spent").asString()).isEqualTo("16500.00");
                assertThat(row.get("monthlyRemainder").asString()).isEqualTo("1500.00");
            }
            assertThat(missing.get("incomingCarryover").isNull()).isTrue();
            assertThat(missing.get("available").isNull()).isTrue();
            assertThat(known.get("incomingCarryover").asString()).isEqualTo("0.00");
            assertThat(known.get("available").asString()).isEqualTo("1500.00");

            // Earlier known history cannot make a later plan-only snapshot complete.
            jdbc.sql("INSERT INTO category_month VALUES ('owner-b','2027-01','groceries',800,0,0)").update();
            assertThat(category(b, "").get("incomingCarryover").isNull()).isTrue();
            assertThat(category(b, "").get("available").isNull()).isTrue();
            jdbc.sql("UPDATE category_month SET revision=1 WHERE owner='owner-b' AND period='2027-01' AND category='groceries'").update();
            assertThat(category(b, "").get("incomingCarryover").asString()).isEqualTo("800.00");
            assertThat(category(b, "").get("available").asString()).isEqualTo("2300.00");
            jdbc.sql("DELETE FROM category_month WHERE owner='owner-b' AND period='2027-01' AND category='groceries'").update();

            jdbc.sql("UPDATE category_month SET actual=0, revision=0 WHERE owner='owner-a' AND category='groceries'").update();
            assertThat(category(a, "").get("spent").isNull()).isTrue();
            jdbc.sql("UPDATE category_month SET revision=1 WHERE owner='owner-a' AND category='groceries'").update();
            assertThat(category(a, "").get("spent").asString()).isEqualTo("0.00");
            jdbc.sql("""
                    INSERT INTO budget_actual_fx(owner,period,field,currency,amount)
                    VALUES ('owner-b','2027-03','amount-groceries','USD','2.00')
                    """).update();
            assertThat(category(b, "").get("monthlyRemainder").isNull()).isTrue();
            jdbc.sql("""
                    UPDATE budget_actual_fx SET rate='81.25', effective_date='2027-02-28', source='fixture'
                    WHERE owner='owner-b' AND field='amount-groceries'
                    """).update();
            assertThat(category(b, "").get("available").asString()).isEqualTo("1337.50");
        }
    }

    @Test
    void repeatedReadsProjectJanuaryWithoutMaterializingSettings(@TempDir Path temp) throws Exception {
        try (var app = application(temp, "2028-03")) {
            var browser = MarchBudgetTest.signedIn(app, "owner-a");
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("INSERT INTO category VALUES ('groceries', 'Groceries', 100)").update();
            jdbc.sql("INSERT INTO planning_settings VALUES ('owner-a','2027-12',50000,'0/1',7)").update();
            jdbc.sql("""
                    INSERT INTO planning_category VALUES
                    ('owner-a','2027-12','groceries','Groceries','essential',1,'amount','500',500)
                    """).update();
            jdbc.sql("INSERT INTO category_month VALUES ('owner-a','2027-10','groceries',200,1200,1)").update();
            String snapshot = "SELECT since, revision FROM planning_settings WHERE owner='owner-a' ORDER BY since";
            var before = jdbc.sql(snapshot).query().listOfRows();
            assertThat(category(browser, "").get("planned").asString()).isEqualTo("100.00");
            assertThat(category(browser, "").get("planned").asString()).isEqualTo("100.00");
            assertThat(jdbc.sql(snapshot).query().listOfRows()).isEqualTo(before);
            assertThat(jdbc.sql("SELECT count(*) FROM planning_category WHERE owner='owner-a' AND since='2028-01'")
                    .query(Integer.class).single()).isZero();
            // The legacy read still materializes its rollover, with the identical financial result.
            var actual = app.getBean(MonthStore.class).read("owner-a", YearMonth.of(2028, 3));
            assertThat(actual.categories().stream().filter(row -> row.code().equals("groceries"))
                    .findFirst().orElseThrow().plan()).isEqualTo(100);
            assertThat(category(browser, "").get("planned").asString()).isEqualTo("100.00");
        }
    }

    private static ConfigurableApplicationContext application(Path temp, String period) {
        return new SpringApplicationBuilder(FinanceLabApplication.class).profiles("demo")
                .run("--budget.current-month=" + period, "--server.port=0", "--server.address=127.0.0.1",
                        "--spring.datasource.url=jdbc:sqlite:" + temp.resolve("budget.sqlite"),
                        "--budget.owner-a-password=fixture-owner-a", "--budget.owner-b-password=fixture-owner-b");
    }

    private static JsonNode category(MarchBudgetTest.Browser browser, String query) throws Exception {
        var response = browser.get(API + query);
        assertThat(response.status()).isEqualTo(200);
        var data = JSON.readTree(response.html().body().text());
        assertThat(data.get("currency").asString()).isEqualTo("RUB");
        for (var row : data.get("categories")) {
            if (row.get("code").asString().equals("groceries")) return row;
        }
        throw new AssertionError("Missing groceries in " + data);
    }
}
