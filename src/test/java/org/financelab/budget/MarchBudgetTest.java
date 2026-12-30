package org.financelab.budget;

import jakarta.servlet.Filter;
import jakarta.servlet.SessionTrackingMode;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.math.BigInteger;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.DefaultCsrfToken;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.context.support.GenericWebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MarchBudgetTest {
    private static final String MARCH = "/months/2027-03";
    private static final String EDIT = MARCH + "?edit=true";
    @TempDir Path directory;

    @Test
    void openingBufferCanExceedTheRangeOfASingleSavedAmount() throws Exception {
        try (var app = start(true)) {
            var jdbc = app.getBean(JdbcClient.class);
            for (String month : List.of("2027-01", "2027-02")) {
                jdbc.sql("""
                        INSERT INTO category_month (owner, period, category, plan, actual)
                        VALUES ('owner-a', ?, 'food', ?, 0)
                        ON CONFLICT (owner, period, category) DO UPDATE SET plan = excluded.plan, actual = 0
                        """).param(month).param(Long.MAX_VALUE).update();
            }
            var owner = signedIn(app, "owner-a");
            var march = owner.get(MARCH);
            assertThat(march.status()).isEqualTo(200);
            // Both opening buffers include the demo's 2,000-ruble food deficit from 2026.
            String expected = "18 446 744 073 709 549 614 ₽";
            assertThat(march.html().expectFirst("#row-food .buffer").text()).isEqualTo(expected);
            var year = owner.get("/years/2027");
            assertThat(year.status()).isEqualTo(200);
            assertThat(year.html().expectFirst("#row-food .buffer").text()).isEqualTo(expected);
        }
    }

    @Test
    void reopensAfterSavingHistoricalActualsWhoseSumExceedsLongRange() throws Exception {
        List<String> periods = List.of("2026-01", "2026-02");
        String planningValue = """
                SELECT value FROM planning_category
                 WHERE owner = ? AND since = '2027-01' AND category = 'food'
                """;
        try (var app = start()) {
            var owner = signedIn(app, "owner-a");
            for (String period : periods) {
                var history = owner.get("/history/" + period).html();
                assertThat(owner.saveHistory(history, Map.of("amount-food", Long.toString(Long.MAX_VALUE))).status())
                        .isEqualTo(302);
            }
            var jdbc = app.getBean(JdbcClient.class);
            assertThat(jdbc.sql(planningValue).param("owner-a").query(String.class).single())
                    .isEqualTo("288000");
            jdbc.sql("""
                    INSERT INTO category_month (owner, period, category, plan, actual)
                    SELECT 'legacy-owner', period, category, plan, actual FROM category_month
                     WHERE owner = 'owner-a' AND category = 'food' AND period <= '2027-01'
                    """).update();
        }
        try (var reopened = start()) {
            var jdbc = reopened.getBean(JdbcClient.class);
            assertThat(jdbc.sql(planningValue).param("owner-a").query(String.class).single())
                    .isEqualTo("288000");
            assertThat(jdbc.sql(planningValue).param("legacy-owner").query(String.class).single())
                    .isEqualTo("18446744073709791614");
            var preview = settingsPreview(reopened, "legacy-owner");
            assertThat(preview.fields()).singleElement().satisfies(food -> {
                assertThat(food.annual()).isEqualTo("18446744073709791614");
                assertThat(food.amount()).isEqualTo("1537228672809149301");
            });
            var owner = signedIn(reopened, "owner-a");
            for (String period : periods) {
                var month = owner.get("/months/" + period);
                assertThat(month.status()).isEqualTo(200);
                assertThat(month.html().expectFirst("#row-food .actual").text())
                        .isEqualTo("9 223 372 036 854 775 807 ₽");
            }
        }
    }

    @Test
    void legacySettingsKeepJanuaryPlanWithoutHistoryAndRespectRecordedZero() throws Exception {
        try (var app = start()) {
            var jdbc = app.getBean(JdbcClient.class);
            for (String owner : List.of("absent", "zero")) {
                jdbc.sql("INSERT INTO category_month VALUES (?, '2027-01', 'food', 7000, 0, 0)").param(owner).update();
                int revision = owner.equals("zero") ? 1 : 0;
                jdbc.sql("INSERT INTO category_month VALUES (?, '2026-12', 'food', 7000, 0, ?)").params(owner, revision).update();
            }
        }
        try (var reopened = start()) {
            var absent = settingsPreview(reopened, "absent").fields().getFirst();
            assertThat(absent.amount()).isEqualTo("7000");
            assertThat(absent.annual()).isEmpty();
            var zero = settingsPreview(reopened, "zero").fields().getFirst();
            assertThat(zero.amount()).isEqualTo("0");
            assertThat(zero.annual()).isEqualTo("0");
        }
    }

    private static PlanCalculator.Preview settingsPreview(ConfigurableApplicationContext app, String owner) throws Exception {
        var response = mockMvc(app).perform(get("/settings").principal(() -> owner)
                        .requestAttr("_csrf", new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", "fixture")))
                .andExpect(status().isOk()).andReturn().getResponse();
        var form = Jsoup.parse(response.getContentAsString(StandardCharsets.UTF_8)).expectFirst("#plan-form");
        return JSON.readValue(form.attr("data-initial"), PlanCalculator.Preview.class);
    }

    @Test
    void sessionsUseCookiesAndLogoutRequiresCsrf() throws Exception {
        try (var app = startPilot("synthetic-session-password")) {
            var web = (WebApplicationContext) app;
            assertThat(web.getServletContext().getEffectiveSessionTrackingModes())
                    .containsExactly(SessionTrackingMode.COOKIE);

            var browser = new Browser(app);
            browser.login("pilot-owner", "synthetic-session-password");
            var month = browser.get(MARCH);
            assertThat(month.status()).isEqualTo(200);
            assertThat(browser.post("/logout", Map.of()).status()).isEqualTo(403);
            assertThat(browser.get(MARCH).status()).isEqualTo(200);
            var logout = month.html().expectFirst("form[action=\"/logout\"]");
            assertThat(browser.postForm(logout, Map.of()).status()).isEqualTo(302);
            assertThat(browser.get(MARCH).status()).isEqualTo(302);
        }
    }

    @Test
    void measuresSyntheticScreenTraffic() throws Exception {
        Map<String, String> screens = new LinkedHashMap<>();
        screens.put("/months/{month}", MARCH);
        screens.put("/history/{month}", "/history/2027-02"); // History only serves completed months.
        screens.put("/investments/{month}", "/investments/2027-03");
        screens.put("/years/{year}", "/years/2027");
        screens.put("/settings", "/settings");
        screens.put("/fire", "/fire");

        try (var app = start()) {
            var visitor = signedIn(app, "owner-a");
            var probe = new Browser(app);
            for (var screen : screens.entrySet()) {
                assertThat(visitor.measure("GET", screen.getValue(), 200, null).error())
                        .as("Warm-up GET %s (expected HTTP 200)", screen.getKey()).isFalse();
            }
            assertThat(probe.measure("HEAD", "/", 200, null).error())
                    .as("Warm-up HEAD / (expected HTTP 200)").isFalse();

            Map<String, List<RequestSample>> samples = new LinkedHashMap<>();
            screens.keySet().forEach(route -> samples.put("GET " + route, new ArrayList<>()));
            String probeRoute = "HEAD /";
            samples.put(probeRoute, new ArrayList<>());
            int journeys = 20;
            int completedJourneys = 0;
            var process = ProcessHandle.current();
            var memory = ManagementFactory.getMemoryMXBean();
            long heapBefore = memory.getHeapMemoryUsage().getUsed();
            long maxSampledHeap = heapBefore;
            var cpuBefore = process.info().totalCpuDuration();
            Instant start = Instant.now();
            for (int journey = 0; journey < journeys; journey++) {
                boolean complete = true;
                for (var screen : screens.entrySet()) {
                    var sample = visitor.measure("GET", screen.getValue(), 200, null);
                    samples.get("GET " + screen.getKey()).add(sample);
                    complete &= !sample.error();
                }
                if (complete) {
                    completedJourneys++;
                }
                samples.get(probeRoute).add(probe.measure("HEAD", "/", 200, null));
                maxSampledHeap = Math.max(maxSampledHeap, memory.getHeapMemoryUsage().getUsed());
            }
            Instant end = Instant.now();
            var cpuAfter = process.info().totalCpuDuration();
            String cpuMillis = cpuBefore.flatMap(before -> cpuAfter.map(after -> after.minus(before)))
                    .map(duration -> Long.toString(duration.toMillis())).orElse("unavailable");
            int screenRequests = screens.keySet().stream().mapToInt(route -> samples.get("GET " + route).size()).sum();
            int probes = samples.get(probeRoute).size();
            String report = String.format(Locale.ROOT, "Synthetic workload release=%s start=%s end=%s journeys=%d completed=%d "
                            + "httpRequests=%d screenRequests=%d healthProbes=%d realVisits=0 processCpuMs=%s "
                            + "initialHeapBytes=%d maxSampledHeapBytes=%d%n",
                    System.getProperty("budget.measurement.release", "local-source"), start, end, journeys,
                    completedJourneys, screenRequests + probes, screenRequests, probes, cpuMillis,
                    heapBefore, maxSampledHeap);
            System.out.print(report);


            for (var route : samples.entrySet()) {
                var requests = route.getValue();
                var summary = RouteSummary.from(requests);
                System.out.printf(Locale.ROOT, "%s requests=%d errors=%d p50Ms=%.3f p95Ms=%.3f%n",
                        route.getKey(), requests.size(), summary.errors(), summary.p50Millis(), summary.p95Millis());
            }
            assertThat(completedJourneys).isEqualTo(20);
            assertThat(report).contains("httpRequests=140 screenRequests=120 healthProbes=20 realVisits=0 ");
            assertThat(samples.values()).allSatisfy(requests -> assertThat(requests).hasSize(journeys));
            assertThat(samples).allSatisfy((route, requests) ->
                    assertThat(requests).as(route).noneMatch(RequestSample::error));
        }
    }

    @Test
    void reportsNearestRankPercentilesIncludingFailedAttempts() {
        var samples = new ArrayList<RequestSample>();
        for (int millis = 20; millis > 0; millis--) {
            samples.add(new RequestSample(Duration.ofMillis(millis).toNanos(), millis == 19));
        }
        assertThat(RouteSummary.from(samples)).isEqualTo(new RouteSummary(1, 10.0, 19.0));
    }

    @Test
    void classifiesUnexpectedStatusesAndRedirectDestinationsAsErrors() throws Exception {
        try (var app = start()) {
            var client = new Browser(app);
            assertThat(client.measure("HEAD", MARCH, 200, null).error()).isTrue();
            assertThat(client.measure("HEAD", MARCH, 302, "/fire").error()).isTrue();
            assertThat(client.measure("HEAD", MARCH, 302, "/login").error()).isFalse();
        }
    }

    private record RouteSummary(long errors, double p50Millis, double p95Millis) {
        static RouteSummary from(List<RequestSample> requests) {
            long[] sorted = requests.stream().mapToLong(RequestSample::nanos).sorted().toArray();
            long errors = requests.stream().filter(RequestSample::error).count();
            return new RouteSummary(errors, percentileMillis(sorted, 0.50), percentileMillis(sorted, 0.95));
        }
    }

    private static double percentileMillis(long[] sortedNanos, double fraction) {
        return sortedNanos[(int) Math.ceil(fraction * sortedNanos.length) - 1] / 1_000_000.0;
    }

    private record RequestSample(long nanos, boolean error) {}

    @Test
    void privacyPolicyIsAvailableBeforeSignInAndFromSignedInPages() throws Exception {
        String password = "synthetic-privacy-test-password";
        try (var app = startPilot(password)) {
            var browser = new Browser(app);
            var publicPolicy = browser.get("/privacy");
            assertThat(publicPolicy.status()).isEqualTo(200);
            assertThat(publicPolicy.html().expectFirst("main time").text()).isEqualTo(RegisteredAccounts.PRIVACY_NOTICE);
            assertThat(publicPolicy.html().select("main h2").eachText()).containsExactly(
                    "Регистрация, вход и восстановление доступа", "Данные бюджета", "Журналы приложения", "Аналитика");
            assertThat(publicPolicy.html().select("form, script")).isEmpty();
            assertThat(publicPolicy.html().selectFirst("main").text()).contains(
                    "Yandex Cloud Object Storage",
                    "подтвердить при запуске пилота",
                    "фактическими расходами",
                    "в защищённом журнале вне сервера пилота",
                    "Сообщения об ошибках могут содержать сведения о запросе.");

            var login = browser.get("/login");
            assertThat(login.status()).isEqualTo(200);
            assertThat(login.html().select("main p:has(a[href=/privacy]) + form[action=/login]")).hasSize(1);
            assertThat(login.html().select("footer a[href=/privacy]")).hasSize(1);
            assertThat(login.html().select("a[href=/register]")).isEmpty();
            assertThat(browser.get("/register").status()).isEqualTo(404);
            String blockedUsername = "synthetic-disabled-registration";
            var registration = browser.post("/register", Map.of(
                    "username", blockedUsername, "password", "synthetic-registration-password",
                    "privacyNotice", RegisteredAccounts.PRIVACY_NOTICE, "_csrf", csrf(login.html())));
            assertThat(registration.status()).isEqualTo(404);
            assertThat(app.getBean(RegisteredAccounts.class).find(blockedUsername)).isEmpty();
            assertThat(browser.get(MARCH).status()).isEqualTo(302);

            browser.login("pilot-owner", password);
            for (String path : List.of(MARCH, EDIT, "/settings", "/history/2027-02", "/years/2027", "/investments/2027-03", "/fire")) {
                var page = browser.get(path);
                assertThat(page.status()).as(path).isEqualTo(200);
                assertThat(page.html().select("footer a[href=/privacy]")).as(path).hasSize(1);
            }
            var accounts = app.getBean(InvestmentStore.class);
            accounts.addAccount(PilotIdentity.ID, "Synthetic brokerage");
            long id = accounts.read(PilotIdentity.ID, YearMonth.of(2027, 3)).getFirst().id();
            var ledger = browser.get("/investments/2027-03/accounts/" + id + "/ledger");
            assertThat(ledger.status()).isEqualTo(200);
            assertThat(ledger.html().select("footer a[href=/privacy]")).hasSize(1);
            var signedInPolicy = browser.get("/privacy");
            assertThat(signedInPolicy.status()).isEqualTo(200);
            assertThat(signedInPolicy.html().selectFirst("main").text())
                    .isEqualTo(publicPolicy.html().selectFirst("main").text());
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void rejectedFormValuesStayOutOfApplicationLogs(CapturedOutput output) throws Exception {
        String password = "synthetic-privacy-test-password";
        String marker = "synthetic-private-planning-income";
        try (var app = startPilot(password)) {
            var browser = new Browser(app);
            browser.login("pilot-owner", password);
            var page = browser.get(EDIT);
            var response = browser.post("/months/linked-value", Map.of(
                    "unit", "percent", "value", "10", "planningIncome", marker, "_csrf", csrf(page.html())));

            assertThat(output.getAll().contains(marker)).as("application logs contain the rejected value").isFalse();
            assertThat(response.status()).isEqualTo(400);
            assertThat(response.html().body().text()).isEqualTo("Укажите корректный плановый доход.");
            var token = csrf(page.html());
            String invalidAccount = "synthetic-invalid-account-id";
            String invalidKind = "synthetic-invalid-product-type";
            var accounts = browser.post("/fire/accounts", Map.of("accountIds", invalidAccount, "_csrf", token));
            var investment = browser.post("/investments/2027-03/accounts", Map.of(
                    "kind", invalidKind, "name", "Synthetic account", "_csrf", token));
            for (var rejected : List.of(accounts, investment)) {
                assertThat(rejected.status()).isEqualTo(400);
                assertThat(rejected.html().body().text()).isEqualTo("Проверьте значение поля.");
            }
            assertThat(output.getAll()).doesNotContain(invalidAccount, invalidKind);
        }
    }

    @Test
    void linkedValuesAcceptValidAmountAndPercentInputs() throws Exception {
        try (var app = start()) {
            var owner = signedIn(app, "owner-a");
            var token = csrf(owner.get(EDIT).html());
            var amount = owner.post("/months/linked-value", Map.of("unit", "amount", "value", "125",
                    "planningIncome", "500", "_csrf", token));
            assertThat(amount.status()).isEqualTo(200);
            assertThat(amount.html().body().text()).isEqualTo("25");
            var percent = owner.post("/months/linked-value", Map.of("unit", "percent", "value", "20",
                    "planningIncome", "500", "_csrf", token));
            assertThat(percent.status()).isEqualTo(200);
            assertThat(percent.html().body().text()).isEqualTo("100");
        }
    }

    @Test
    void signOutRestoresTheGuestLanguageInTheSameBrowser() throws Exception {
        try (var app = start()) {
            var browser = new Browser(app);
            var guest = browser.get("/login").html();
            assertThat(browser.postForm(guest.expectFirst(".language-picker"),
                    Map.of("language", "ru", "screen", "/login")).status()).isEqualTo(303);

            browser.login("owner-a", "fixture-owner-a");
            var month = browser.get(EDIT).html();
            assertThat(browser.postForm(month.expectFirst(".language-picker"),
                    Map.of("language", "en", "screen", EDIT)).status()).isEqualTo(303);
            month = browser.get(EDIT).html();
            assertThat(month.expectFirst("html").attr("lang")).isEqualTo("en");
            var invalid = browser.post("/months/linked-value", Map.of("unit", "amount", "value", "1",
                    "planningIncome", "invalid", "_csrf", csrf(month)));
            assertThat(invalid.status()).isEqualTo(400);
            assertThat(invalid.html().body().text()).isEqualTo("Enter a valid planning income.");

            assertThat(browser.postForm(month.expectFirst("form[action=/logout]"), Map.of()).status()).isEqualTo(302);
            assertThat(browser.get("/login").html().expectFirst("html").attr("lang")).isEqualTo("ru");
            browser.login("owner-b", "fixture-owner-b");
            var other = browser.get(EDIT).html();
            assertThat(other.expectFirst("html").attr("lang")).isEqualTo("ru");
            assertThat(browser.postForm(other.expectFirst("form[action=/logout]"), Map.of()).status()).isEqualTo(302);
            browser.login("owner-a", "fixture-owner-a");
            assertThat(browser.get(EDIT).html().expectFirst("html").attr("lang")).isEqualTo("en");
        }
    }

    @Test
    void switchesGuestAndAccountLanguageWithoutChangingTheScreenOrStoredRubles() throws Exception {
        try (var app = startCashTest("2027-03")) {
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app)
                    .addFilters(app.getBean("springSecurityFilterChain", Filter.class)).build();
            var guest = mvc.perform(get("/login?error")).andExpect(status().isOk()).andReturn();
            Document russianLogin = page(guest);
            assertThat(russianLogin.expectFirst("html").attr("lang")).isEqualTo("ru");
            var guestSwitch = switchLanguage(mvc, guest, "en");
            assertThat(guestSwitch.getHeader("Location")).isEqualTo("/login?error");
            assertThat(guestSwitch.getHeader("Set-Cookie")).contains("budget-language=en", "Max-Age=31536000");
            var languageCookie = new Cookie("budget-language", "en");
            Document englishLogin = page(mvc.perform(get("/login?error").cookie(languageCookie))
                    .andExpect(status().isOk()).andReturn());
            assertThat(englishLogin.expectFirst("html").attr("lang")).isEqualTo("en");
            assertThat(englishLogin.text()).contains("Sign in to your budget", "Incorrect username or password.");
            assertThat(englishLogin.expectFirst("main a[href=/privacy]").text()).isEqualTo("Privacy policy (Russian)");
            assertThat(englishLogin.expectFirst("footer a[href=/privacy]").text()).isEqualTo("Privacy policy (Russian)");

            var owner = languageTestLogin(mvc, "owner-a");
            Document editor = page(mvc.perform(get(EDIT).session(owner)).andExpect(status().isOk()).andReturn());
            var fields = new LinkedMultiValueMap<String, String>();
            monthFields(editor).forEach(fields::set);
            fields.set("income", "12345");
            mvc.perform(post(MARCH).session(owner).params(fields)).andExpect(status().isFound());
            var month = page(mvc.perform(get(MARCH).session(owner)).andExpect(status().isOk()).andReturn());
            var reconciliation = month.expectFirst("#cash-reconciliation-form");
            mvc.perform(post(reconciliation.attr("action")).session(owner)
                    .param("_csrf", reconciliation.expectFirst("input[name=_csrf]").val())
                    .param("referenceDate", "2027-03-15").param("cardBalance", "50000"))
                    .andExpect(status().isFound());
            var edit = mvc.perform(get(EDIT).session(owner)).andExpect(status().isOk()).andReturn();
            String amount = page(edit).expectFirst("#actual-income").wholeText();

            assertThat(switchLanguage(mvc, edit, "en").getHeader("Location")).isEqualTo(EDIT);
            Document englishEdit = page(mvc.perform(get(EDIT).session(owner)).andExpect(status().isOk()).andReturn());
            assertThat(englishEdit.expectFirst("html").attr("lang")).isEqualTo("en");
            assertThat(englishEdit.expectFirst("h1").text()).isEqualTo("March 2027");
            assertThat(englishEdit.expectFirst("#actual-income").wholeText()).isEqualTo(amount);
            assertThat(amount).isEqualTo("12 345 ₽");
            assertThat(englishEdit.expectFirst("#month-form input[name=income]").val())
                    .isEqualTo(page(edit).expectFirst("#month-form input[name=income]").val());
            assertThat(englishEdit.text()).contains("Monthly income, ₽", "No plan yet.");
            Document englishMonth = page(mvc.perform(get(MARCH).session(owner)).andExpect(status().isOk()).andReturn());
            assertThat(englishMonth.expectFirst("#cash-reference-date").text()).isEqualTo("March 15, 2027");
            assertThat(englishMonth.expectFirst("input[name=referenceDate]").attr("max")).isEqualTo("2027-03-31");
            monthFields(englishEdit).forEach(fields::set);
            fields.set("income", "12.5");
            var invalid = mvc.perform(post(MARCH).session(owner).params(fields)).andExpect(status().is(422)).andReturn();
            assertThat(page(invalid).text()).contains("Enter a whole-ruble amount without kopecks.");

            var returningOwner = languageTestLogin(mvc, "owner-a");
            var settings = mvc.perform(get("/settings").session(returningOwner)).andExpect(status().isOk()).andReturn();
            var returningSettings = page(settings);
            assertThat(returningSettings.expectFirst("html").attr("lang")).isEqualTo("en");
            if (packagedNavigation()) {
                assertThat(returningSettings.select("select[name=language]")).isEmpty();
            } else {
                assertThat(returningSettings.expectFirst("select[name=language] option[selected]").val()).isEqualTo("en");
            }
            for (String path : List.of("/years/2027", "/history/2027-02", "/investments/2027-03", "/fire")) {
                var screen = mvc.perform(get(path).session(returningOwner)).andExpect(status().isOk()).andReturn();
                assertThat(page(screen).expectFirst("html").attr("lang")).isEqualTo("en");
            }
            var other = mvc.perform(get(EDIT).session(languageTestLogin(mvc, "owner-b")))
                    .andExpect(status().isOk()).andReturn();
            assertThat(page(other).expectFirst("html").attr("lang")).isEqualTo("ru");

            assertThat(switchLanguage(mvc, settings, "ru").getHeader("Location")).isEqualTo("/settings");
            Document restored = page(mvc.perform(get(EDIT).session(returningOwner)).andExpect(status().isOk()).andReturn());
            assertThat(restored.expectFirst("h1").text()).isEqualTo("Март 2027");
            assertThat(restored.expectFirst("#actual-income").wholeText()).isEqualTo(amount);
        }
    }

    @Test
    void languageSwitchReturnsToSupportedScreens() throws Exception {
        try (var app = startCashTest("2027-03")) {
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app)
                    .addFilters(app.getBean("springSecurityFilterChain", Filter.class)).build();
            var login = mvc.perform(get("/login")).andExpect(status().isOk()).andReturn();
            var session = (MockHttpSession) login.getRequest().getSession(false);
            String token = csrf(page(login));
            for (var route : Map.of(
                    "/", "/",
                    EDIT, EDIT,
                    "/investments?month=3&year=2027", "/investments?month=3&year=2027",
                    "/investments/2027-03/accounts/2/ledger", "/investments/2027-03/accounts/2/ledger",
                    "/settings?tab=archive", "/settings",
                    "/archived", "/",
                    "/months/spring", "/").entrySet()) {
                var result = mvc.perform(post("/language").session(session).param("_csrf", token)
                                .param("language", "en").param("screen", route.getKey()))
                        .andExpect(status().isSeeOther()).andReturn();
                assertThat(result.getResponse().getHeader("Location")).as(route.getKey()).isEqualTo(route.getValue());
            }
        }
    }

    private static Document page(MvcResult result) throws Exception {
        return Jsoup.parse(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static MockHttpSession languageTestLogin(MockMvc mvc, String owner) throws Exception {
        var login = mvc.perform(get("/login")).andExpect(status().isOk()).andReturn();
        var authenticated = mvc.perform(post("/login").session((MockHttpSession) login.getRequest().getSession(false))
                .param("username", owner).param("password", "fixture-" + owner).param("_csrf", csrf(page(login))))
                .andExpect(status().isFound()).andReturn();
        return (MockHttpSession) authenticated.getRequest().getSession(false);
    }

    private static MockHttpServletResponse switchLanguage(
            MockMvc mvc, MvcResult current, String language) throws Exception {
        Element picker = page(current).expectFirst(".language-picker");
        return mvc.perform(post(picker.attr("action")).session((MockHttpSession) current.getRequest().getSession(false))
                .param("language", language).param("screen", picker.expectFirst("input[name=screen]").val())
                .param("_csrf", picker.expectFirst("input[name=_csrf]").val()))
                .andExpect(status().isSeeOther()).andReturn().getResponse();
    }

    @Test
    void pilotReopensTheSameMonthFromAnotherSessionAndAfterCredentialRotation() throws Exception {
        String login = "pilot-owner";
        String firstPassword = "first-synthetic-pilot-password";
        String replacement = "replacement-synthetic-pilot-password";
        try (var app = startPilot(firstPassword)) {
            var desktop = new Browser(app);
            var phone = new Browser(app);
            assertThat(desktop.get(MARCH).status()).isEqualTo(302);
            for (String fixture : List.of("owner-a", "owner-b")) {
                desktop.login(fixture, "fixture-" + fixture);
                assertThat(desktop.get(MARCH).status()).isEqualTo(302);
            }
            desktop.login(login, firstPassword);
            phone.login(login, firstPassword);
            Document empty = desktop.get(MARCH).html();
            assertThat(empty.text()).contains("План пока не задан");
            assertThat(empty.expectFirst("#actual-income").text()).isEqualTo("0 ₽");
            assertThat(app.getBean(JdbcClient.class).sql("SELECT count(*) FROM category_month")
                    .query(Long.class).single()).isZero();
            assertThat(desktop.save(desktop.get(EDIT).html(), Map.of("income", "12345")).status()).isEqualTo(302);
            assertThat(phone.get(MARCH).html().expectFirst("#actual-income").text()).isEqualTo("12 345 ₽");
        }
        try (var restarted = startPilot(replacement)) {
            var browser = new Browser(restarted);
            browser.login(login, firstPassword);
            assertThat(browser.get(MARCH).status()).isEqualTo(302);
            browser.login(login, replacement);
            assertThat(browser.get(MARCH).html().expectFirst("#actual-income").text()).isEqualTo("12 345 ₽");
        }
    }

    @Test
    void guestUsesEnglishForRegistrationAndRecovery() throws Exception {
        try (var app = startPilot("synthetic-pilot-password", "--budget.registration-enabled=true")) {
            var guest = new Browser(app);
            var registration = guest.get("/register").html();
            var picker = registration.expectFirst("form.language-picker");
            var language = guest.postForm(picker, Map.of("language", "en", "screen", picker.expectFirst("[name=screen]").val()));
            assertThat(language.status()).isEqualTo(303);
            assertThat(language.location()).isEqualTo("/register");

            registration = guest.get(language.location()).html();
            assertThat(registration.expectFirst("html").attr("lang")).isEqualTo("en");
            assertThat(registration.expectFirst("main h1").text()).isEqualTo("Create an account");
            assertThat(registration.expectFirst("main a[href=/privacy]").text()).contains("privacy policy (Russian)");
            String password = "synthetic-registered-password";
            var form = registration.expectFirst("form[action=/register]");
            var missing = guest.postForm(form, Map.of("username", "english-owner", "password", password)).html();
            assertThat(missing.expectFirst("[role=alert]").text()).isEqualTo("Confirm that you have read the privacy policy.");
            form = missing.expectFirst("form[action=/register]");
            var created = guest.postForm(form, Map.of("username", "english-owner", "password", password,
                    "privacyNotice", form.expectFirst("[name=privacyNotice]").val())).html();
            assertThat(created.expectFirst("[role=status]").text()).isEqualTo("Your account has been created.");
            assertThat(created.expectFirst("main").text()).contains("Keep this single-use code in a safe place.");
            String code = created.expectFirst("#recovery-code").text();

            var recovery = guest.get("/recover").html();
            assertThat(recovery.expectFirst("main h1").text()).isEqualTo("Recover access");
            picker = recovery.expectFirst("form.language-picker");
            language = guest.postForm(picker, Map.of("language", "en", "screen", picker.expectFirst("[name=screen]").val()));
            assertThat(language.location()).isEqualTo("/recover");
            var recoverForm = guest.get(language.location()).html().expectFirst("form[action=/recover]");
            var invalid = guest.postForm(recoverForm, Map.of("code", "invalid", "password", password)).html();
            assertThat(invalid.expectFirst("[role=alert]").text()).isEqualTo("The recovery code is invalid or has already been used.");
            var changed = guest.postForm(invalid.expectFirst("form[action=/recover]"),
                    Map.of("code", code, "password", "synthetic-replacement-password")).html();
            assertThat(changed.expectFirst("[role=status]").text()).isEqualTo("Your password has been changed. Sign in again.");
            assertThat(changed.expectFirst("#recovery-code").text()).isNotEqualTo(code);
        }
    }

    @Test
    void registeredOwnersKeepSeparateLanguagePreferencesAcrossBrowsers() throws Exception {
        try (var app = startPilot("synthetic-pilot-password", "--budget.registration-enabled=true")) {
            var accounts = app.getBean(RegisteredAccounts.class);
            String password = "synthetic-registration-password";
            accounts.register("owner-one", password).orElseThrow();
            accounts.register("owner-two", password).orElseThrow();
            var first = new Browser(app);
            var guestPicker = first.get("/login").html().expectFirst("form.language-picker");
            assertThat(first.postForm(guestPicker, Map.of("language", "ru", "screen", "/login")).status()).isEqualTo(303);
            first.login("OWNER-ONE", password);
            var picker = first.get("/recover").html().expectFirst("form.language-picker");
            assertThat(first.postForm(picker, Map.of("language", "en", "screen", "/recover")).status()).isEqualTo(303);
            String stableOwner = accounts.find("owner-one").orElseThrow().owner();
            assertThat(stableOwner).isNotEqualTo("owner-one");
            var jdbc = app.getBean(JdbcClient.class);
            assertThat(jdbc.sql("SELECT owner FROM account_preferences WHERE language = 'en'").query(String.class).list())
                    .containsExactly(stableOwner);

            var returning = new Browser(app);
            returning.login("owner-one", password);
            assertThat(returning.get("/recover").html().expectFirst("main h1").text()).isEqualTo("Recover access");
            assertThat(first.get("/recover").html().expectFirst("main h1").text()).isEqualTo("Recover access");
            var logout = first.get(MARCH).html().expectFirst("form[action=/logout]");
            assertThat(first.postForm(logout, Map.of()).status()).isEqualTo(302);
            assertThat(first.get("/login").html().expectFirst("html").attr("lang")).isEqualTo("ru");
            first.login("owner-two", password);
            assertThat(first.get("/recover").html().expectFirst("main h1").text()).isEqualTo("Восстановить доступ");
        }
    }

    @Test
    void registrationCoexistsWithAnExistingPilotBudget() throws Exception {
        String pilotUsername = "synthetic-configured-pilot";
        String pilotPassword = "synthetic-pilot-password";
        String pilotOption = "--budget.pilot-username=" + pilotUsername;
        String registrationOnlyNotice = "2026-11-28";
        try (var app = startPilot(pilotPassword, pilotOption)) {
            app.getBean(RegisteredAccounts.class).register("existing-owner", "synthetic-existing-password").orElseThrow();
            app.getBean(JdbcClient.class).sql("UPDATE registered_account SET privacy_notice = ? WHERE username = ?")
                    .params(registrationOnlyNotice, "existing-owner").update();
            var pilot = new Browser(app);
            pilot.login(pilotUsername, pilotPassword);
            assertThat(pilot.save(pilot.get(EDIT).html(), Map.of("income", "12345")).status()).isEqualTo(302);
        }

        try (var app = startPilot(pilotPassword, pilotOption, "--budget.registration-enabled=true")) {
            var pilot = new Browser(app);
            pilot.login(pilotUsername, pilotPassword);
            assertThat(pilot.get(MARCH).html().expectFirst("#actual-income").text()).isEqualTo("12 345 ₽");

            var newcomer = new Browser(app);
            String password = "synthetic-registration-password";
            var registration = newcomer.get("/register");
            assertThat(registration.status()).isEqualTo(200);
            var collision = newcomer.post("/register", Map.of(
                    "username", "SYNTHETIC-CONFIGURED-PILOT", "password", password,
                    "privacyNotice", RegisteredAccounts.PRIVACY_NOTICE, "_csrf", csrf(registration.html())));
            assertThat(collision.html().expectFirst("main [role=alert]").text())
                    .isEqualTo("Это имя пользователя недоступно.");
            assertThat(collision.html().select("#recovery-code")).isEmpty();

            String username = "synthetic-new-owner";
            var jdbc = app.getBean(JdbcClient.class);
            var stale = newcomer.post("/register", Map.of(
                    "username", username, "password", password,
                    "privacyNotice", registrationOnlyNotice, "_csrf", csrf(collision.html())));
            assertThat(stale.html().expectFirst("main [role=alert]").text())
                    .contains("Подтвердите ознакомление");
            assertThat(jdbc.sql("SELECT COUNT(*) FROM registered_account WHERE username = ?")
                    .param(username).query(Integer.class).single()).isZero();
            String currentNotice = stale.html().expectFirst("input[name=privacyNotice]").val();
            var created = newcomer.post("/register", Map.of(
                    "username", username, "password", password,
                    "privacyNotice", currentNotice, "_csrf", csrf(stale.html())));
            assertThat(created.html().expectFirst("#recovery-code").text()).matches("[A-Za-z0-9_-]{43}");
            assertThat(jdbc.sql("SELECT privacy_notice FROM registered_account WHERE username = ?")
                    .param(username).query(String.class).single()).isEqualTo(RegisteredAccounts.PRIVACY_NOTICE);
            assertThat(jdbc.sql("SELECT privacy_notice FROM registered_account WHERE username = ?")
                    .param("existing-owner").query(String.class).single()).isEqualTo(registrationOnlyNotice);
            newcomer.login(username, password);
            Document budget = newcomer.get(MARCH).html();
            assertThat(budget.expectFirst("#actual-income").text()).isEqualTo("0 ₽");
            assertThat(budget.text()).contains("План пока не задан");
        }
    }

    @Test
    void conflictingPilotRenameStopsBeforeMigrationAndPreservesBothOwners() throws Exception {
        String pilotPassword = "synthetic-configured-pilot-password";
        String registeredPassword = "synthetic-registered-owner-password";
        String registeredLogin = "registered-owner";
        String registeredId;
        try (var app = startPilot(mockPilot(), pilotPassword)) {
            var accounts = app.getBean(RegisteredAccounts.class);
            accounts.register(registeredLogin, registeredPassword).orElseThrow();
            registeredId = accounts.find(registeredLogin).orElseThrow().owner();
            var investments = app.getBean(InvestmentStore.class);
            investments.addAccount(registeredId, "Registered investment");
            investments.addAccount(PilotIdentity.LEGACY_LOGIN, "Legacy pilot investment");
            app.getBean(JdbcClient.class).sql(
                    "INSERT INTO category_month VALUES (?, '2027-01', 'food', 7000, 0, 0)")
                    .param(PilotIdentity.LEGACY_LOGIN).update();
        }

        assertThatThrownBy(() -> startPilot(mockPilot(), pilotPassword, "--budget.pilot-username=REGISTERED-Owner"))
                .hasRootCauseMessage("The configured pilot username belongs to a registered account. "
                        + "Choose an unused budget.pilot-username and restart.");
        var jdbc = JdbcClient.create(new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("pilot.sqlite")));
        assertThat(jdbc.sql("SELECT owner FROM investment_account WHERE name = 'Legacy pilot investment'")
                .query(String.class).single()).isEqualTo(PilotIdentity.LEGACY_LOGIN);

        String januarySettings = "SELECT owner FROM planning_settings WHERE since = '2027-01'";
        String januaryFoodPlan = "SELECT plan FROM planning_category WHERE since = '2027-01' AND category = 'food'";
        assertThat(jdbc.sql(januarySettings).query(String.class).list()).isEmpty();
        assertThat(jdbc.sql(januaryFoodPlan).query(Integer.class).list()).isEmpty();

        String pilotLogin = "renamed-pilot";
        try (var app = startPilot(pilotPassword, "--budget.pilot-username=" + pilotLogin)) {
            var pilot = new Browser(app);
            pilot.login(pilotLogin, pilotPassword);
            var registered = new Browser(app);
            registered.login(registeredLogin, registeredPassword);
            String investments = "/investments/2027-03";
            assertThat(pilot.get(investments).html().text())
                    .contains("Legacy pilot investment").doesNotContain("Registered investment");
            assertThat(registered.get(investments).html().text())
                    .contains("Registered investment").doesNotContain("Legacy pilot investment");
            assertThat(app.getBean(RegisteredAccounts.class).find(registeredLogin).orElseThrow().owner())
                    .isEqualTo(registeredId);
            assertThat(jdbc.sql("SELECT owner FROM investment_account WHERE name = 'Legacy pilot investment'")
                    .query(String.class).single()).isEqualTo(PilotIdentity.ID);
            assertThat(jdbc.sql(januarySettings).query(String.class).single()).isEqualTo(PilotIdentity.ID);
            assertThat(jdbc.sql(januaryFoodPlan).query(Integer.class).single()).isEqualTo(7000);
        }
    }

    @Test
    void migratesLegacyPilotDataAtomicallyAndKeepsItAcrossUsernameChanges() throws Exception {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("pilot.sqlite"));
        new ResourceDatabasePopulator(new ClassPathResource("sql/pilot-v0.4.0.sql"))
                .execute(source);
        var jdbc = JdbcClient.create(source);
        var tables = List.of("category_month", "month_actuals", "month_figure_recording", "planning_settings",
                "planning_category", "investment_account", "savings_product", "investment_month", "fire_goal",
                "fire_account", "cash_reconciliation", "cash_movement");
        var before = tables.stream().map(table -> jdbc.sql("SELECT * FROM " + table + " ORDER BY rowid")
                .query().listOfRows()).toList();

        jdbc.sql("""
                CREATE TRIGGER interrupt_migration BEFORE UPDATE OF owner ON cash_movement
                BEGIN SELECT RAISE(ABORT, 'synthetic migration failure'); END
                """).update();
        assertThatThrownBy(() -> startPilot(mockPilot(), "synthetic-pilot-password"))
                .hasStackTraceContaining("synthetic migration failure");
        for (int i = 0; i < tables.size(); i++) {
            assertThat(jdbc.sql("SELECT * FROM " + tables.get(i) + " ORDER BY rowid").query().listOfRows())
                    .isEqualTo(before.get(i));
        }
        jdbc.sql("DROP TRIGGER interrupt_migration").update();
        jdbc.sql("INSERT INTO category_month_inherited_plan VALUES ('pilot-owner', '2027-02', 'food')").update();
        jdbc.sql("INSERT INTO planning_category_rollover_copy VALUES ('pilot-owner', '2027-01', 'food')").update();
        jdbc.sql("INSERT INTO planning_automatic_category_rate VALUES ('pilot-owner', '2027-01', 'food')").update();
        jdbc.sql("INSERT INTO category_plan_inception VALUES ('pilot-owner', 'food', '2027-01')").update();

        var migrated = before.stream().map(rows -> rows.stream().map(row -> {
            var expected = new HashMap<>(row);
            if ("pilot-owner".equals(expected.get("owner"))) {
                expected.put("owner", PilotIdentity.ID);
            }
            return expected;
        }).toList()).toList();
        for (String login : List.of("pilot-owner", "renamed-pilot", "renamed-pilot")) {
            String password = login + "-synthetic-password";
            try (var app = login.equals("pilot-owner") ? startPilot(mockPilot(), password)
                    : startPilot(mockPilot(), password, "--budget.pilot-username=" + login)) {
                for (int i = 0; i < tables.size(); i++) {
                    assertThat(jdbc.sql("SELECT * FROM " + tables.get(i) + " ORDER BY rowid").query().listOfRows())
                            .isEqualTo(migrated.get(i));
                }
                for (String table : List.of("category_month_inherited_plan", "planning_category_rollover_copy",
                        "planning_automatic_category_rate", "category_plan_inception")) {
                    assertThat(jdbc.sql("SELECT owner FROM " + table).query(String.class).single()).isEqualTo(PilotIdentity.ID);
                }
                assertThat(jdbc.sql("PRAGMA foreign_key_check").query().listOfRows()).isEmpty();
                var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app)
                        .addFilters(app.getBean("springSecurityFilterChain", Filter.class)).build();
                if (!login.equals("pilot-owner")) {
                    pilotLogin(mvc, "pilot-owner", "pilot-owner-synthetic-password")
                            .andExpect(status().isFound()).andExpect(redirectedUrl("/login?error"));
                }
                var session = (MockHttpSession) pilotLogin(mvc, login, password)
                        .andExpect(status().isFound()).andExpect(redirectedUrl("/"))
                        .andReturn().getRequest().getSession(false);
                Document history = Jsoup.parse(mvc.perform(get("/history/2027-02").session(session))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
                assertThat(history.expectFirst("#income").val()).isEqualTo(Rubles.number(90000));
                assertThat(history.expectFirst("#contributions").val()).isEqualTo(Rubles.number(19000));
                mvc.perform(post("/fire/goals/income").session(session)
                        .param("_csrf", csrf(history)).param("amount", "5000"))
                        .andExpect(status().isFound()).andExpect(redirectedUrl("/fire"));
                assertThat(jdbc.sql("SELECT owner FROM fire_goal WHERE kind = 'income'")
                        .query(String.class).single()).isEqualTo(PilotIdentity.ID);
            }
        }
    }

    @Test
    void reconcilesBudgetCardsWithoutChangingActualsOrCategoryCarry() throws Exception {
        String referenceDate = "2027-03-15";
        var reconciliation = Map.of("referenceDate", referenceDate, "cardBalance", "100 000");
        try (var app = startCashTest("2027-03")) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("""
                    INSERT INTO month_actuals VALUES
                        ('owner-a', '2027-02', 10000, 5000, 0),
                        ('owner-a', '2027-03', 20000, 10000, 0)
                    """).update();
            jdbc.sql("""
                    INSERT INTO category_month (owner, period, category, plan, actual) VALUES
                        ('owner-a', '2027-02', 'food', 18000, 15000),
                        ('owner-a', '2027-03', 'food', 60000, 50000)
                    """).update();
            jdbc.sql("INSERT INTO investment_account VALUES (1, 'owner-a', 'Вклад')").update();
            jdbc.sql("INSERT INTO investment_month VALUES (1, '2027-03', 250000, 1000)").update();
            jdbc.sql("INSERT INTO fire_account VALUES (1)").update();
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app).build();
            Document before = reviewPage(mvc, MARCH);
            assertThat(before.select("#cash-opening")).isEmpty();
            var form = before.expectFirst("#cash-reconciliation-form");
            cashPost(mvc, form, Map.of("referenceDate", "2027-04-01", "cardBalance", "100000"))
                    .andExpect(status().is(422));
            cashPost(mvc, form, reconciliation).andExpect(status().isFound());
            Document reconciled = reviewPage(mvc, MARCH);
            assertCash(reconciled, "150 000 ₽", "100 000 ₽");
            for (String selector : List.of("#actual-income", "#actual-contributions", "#spending",
                    "#row-food .buffer", "#row-food .plan")) {
                assertThat(reconciled.expectFirst(selector).text()).isEqualTo(before.expectFirst(selector).text());
            }
            assertThat(reviewPage(mvc, "/fire").expectFirst("#fire-capital").text()).isEqualTo("250 000 ₽");
            var edit = reviewPage(mvc, EDIT).expectFirst("#month-form");
            cashPost(mvc, edit, Map.of("amount-food", "55000", "correctionDate", referenceDate))
                    .andExpect(status().is(422));
            cashPost(mvc, edit, Map.of("amount-food", "55000", "correctionDate", "2027-03-10"))
                    .andExpect(status().isFound());
            assertCash(reviewPage(mvc, MARCH), "155 000 ₽", "100 000 ₽");
            cashPost(mvc, reviewPage(mvc, EDIT).expectFirst("#month-form"), Map.of("amount-food", "60000"))
                    .andExpect(status().isFound());
            assertCash(reviewPage(mvc, MARCH), "155 000 ₽", "95 000 ₽");
            cashPost(mvc, form, reconciliation).andExpect(status().isFound());
            assertCash(reviewPage(mvc, MARCH), "155 000 ₽", "95 000 ₽");
            assertThat(mvc.perform(get(MARCH).principal(() -> "owner-b")).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString()).doesNotContain("cash-reference-date");
        }
        try (var restarted = startCashTest("2027-04")) {
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) restarted).build();
            assertCash(reviewPage(mvc, MARCH), "155 000 ₽", "95 000 ₽");
            assertThat(reviewPage(mvc, "/fire").expectFirst("#income-total").text()).isEqualTo("1 000 ₽");
            String history = "/history/2027-03";
            cashPost(mvc, reviewPage(mvc, history).expectFirst("#history-form"),
                    Map.of("amount-food", "65000", "correctionDate", "2027-03-10")).andExpect(status().isFound());
            Document corrected = reviewPage(mvc, MARCH);
            assertCash(corrected, "160 000 ₽", "95 000 ₽");
            assertThat(corrected.expectFirst("#spending").text()).isEqualTo("65 000 ₽");
            assertThat(corrected.expectFirst("#row-food .buffer").text()).isEqualTo("3 000 ₽");
            cashPost(mvc, reviewPage(mvc, "/months/2027-04?edit=true").expectFirst("#month-form"),
                    Map.of("income", "2000")).andExpect(status().isFound());
            assertCash(reviewPage(mvc, "/months/2027-04"), "160 000 ₽", "97 000 ₽");
        }
    }

    @Test
    void distinguishesEarlierMonthCorrectionsFromNewExpenses() throws Exception {
        try (var app = startCashTest("2027-03")) {
            var food = new PlanDraft.Row("", "Продукты", "essential", "amount", "60000");
            var plan = PlanCalculator.evaluate(new PlanDraft("60000", "amount", "0", List.of(food)));
            assertThat(app.getBean(PlanStore.class).save("owner-a", YearMonth.of(2027, 3), 0, plan)).isTrue();
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app).build();
            String history = "/history/2027-02";
            var initial = reviewPage(mvc, history).expectFirst("#history-form");
            String spendingField = initial.expectFirst("input[name^=amount-]").attr("name");
            cashPost(mvc, initial, Map.of(spendingField, "50000")).andExpect(status().isFound());
            var form = reviewPage(mvc, MARCH).expectFirst("#cash-reconciliation-form");
            var reconciliation = Map.of("referenceDate", "2027-03-15", "cardBalance", "100000");
            cashPost(mvc, form, reconciliation).andExpect(status().isFound());
            assertCash(reviewPage(mvc, MARCH), "150 000 ₽", "100 000 ₽");

            var februaryForm = reviewPage(mvc, history).expectFirst("#history-form");
            var correctionDate = februaryForm.expectFirst("#correctionDate");
            assertThat(correctionDate.attr("min")).isEqualTo("2027-02-01");
            assertThat(correctionDate.attr("max")).isEqualTo("2027-02-28");
            cashPost(mvc, februaryForm, Map.of(spendingField, "55000", "correctionDate", "2027-03-10"))
                    .andExpect(status().is(422));
            cashPost(mvc, februaryForm, Map.of(spendingField, "55000", "correctionDate", "2027-02-10"))
                    .andExpect(status().isFound());
            assertCash(reviewPage(mvc, MARCH), "155 000 ₽", "100 000 ₽");

            cashPost(mvc, reviewPage(mvc, history).expectFirst("#history-form"), Map.of(spendingField, "60000"))
                    .andExpect(status().isFound());
            assertCash(reviewPage(mvc, MARCH), "155 000 ₽", "95 000 ₽");
            cashPost(mvc, form, reconciliation).andExpect(status().isFound());
            assertCash(reviewPage(mvc, MARCH), "155 000 ₽", "95 000 ₽");
        }
    }

    @Test
    void backdatedReconciliationSeparatesAlreadyRecordedLaterSpending() throws Exception {
        try (var app = startCashTest("2027-03")) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("""
                    INSERT INTO category_month (owner, period, category, plan, actual)
                    VALUES ('owner-a', '2027-03', 'food', 60000, 50000)
                    """).update();
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app).build();
            cashPost(mvc, reviewPage(mvc, EDIT).expectFirst("#month-form"), Map.of("amount-food", "55000"))
                    .andExpect(status().isFound());
            var form = reviewPage(mvc, MARCH).expectFirst("#cash-reconciliation-form");
            var backdated = Map.of("referenceDate", "2027-03-15", "cardBalance", "100000");
            cashPost(mvc, form, backdated).andExpect(status().isFound());
            assertCash(reviewPage(mvc, MARCH), "150 000 ₽", "95 000 ₽");
            cashPost(mvc, form, Map.of("referenceDate", "2027-03-31", "cardBalance", "95000"))
                    .andExpect(status().isFound());
            assertThat(reviewPage(mvc, MARCH).expectFirst("#cash-opening").text()).isEqualTo("150 000 ₽");
            cashPost(mvc, form, backdated).andExpect(status().isFound());
            assertCash(reviewPage(mvc, MARCH), "150 000 ₽", "95 000 ₽");
            cashPost(mvc, form, Map.of("referenceDate", "2027-03-15", "cardBalance", "105000"))
                    .andExpect(status().isFound());
            Document updated = reviewPage(mvc, MARCH);
            assertThat(updated.expectFirst("#cash-opening").text()).isEqualTo("155 000 ₽");
            assertThat(updated.expectFirst("#cash-balance").text()).isEqualTo("100 000 ₽");
        }
    }

    private ConfigurableApplicationContext startCashTest(String month) {
        return new SpringApplicationBuilder(FinanceLabApplication.class).profiles("fixture")
                .contextFactory(webType -> new GenericWebApplicationContext(new MockServletContext()))
                .run("--spring.datasource.url=jdbc:sqlite:" + directory.resolve("cash.sqlite"),
                        "--budget.current-month=" + month,
                        "--budget.owner-a-password=fixture-owner-a", "--budget.owner-b-password=fixture-owner-b",
                        "--spring.main.banner-mode=off", "--logging.level.root=WARN");
    }

    private static ResultActions cashPost(MockMvc mvc, Element form, Map<String, String> edits) throws Exception {
        var fields = new LinkedMultiValueMap<String, String>();
        for (var input : form.select("input[name]:not([disabled])")) {
            fields.set(input.attr("name"), input.val());
        }
        edits.forEach(fields::set);
        return mvc.perform(post(form.attr("action")).principal(() -> "owner-a").params(fields));
    }

    private static void assertCash(Document page, String opening, String balance) {
        assertThat(page.expectFirst("#cash-reference-date").text()).isEqualTo("2027-03-15");
        assertThat(page.expectFirst("#cash-reference-balance").text()).isEqualTo("100 000 ₽");
        assertThat(page.expectFirst("#cash-opening").text()).isEqualTo(opening);
        assertThat(page.expectFirst("#cash-balance").text()).isEqualTo(balance);
    }

    @Test
    void savedReplacementSurvivesRefreshRepeatAndRestart() throws Exception {
        try (var app = start()) {
            var desktop = signedIn(app, "owner-a");
            var phone = signedIn(app, "owner-a");
            Document form = desktop.get(EDIT).html();
            assertThat(form.expectFirst("#amount-food").val()).isEqualTo("6 000");
            assertMonth(phone.get(MARCH).html(), "6 000", "20 000", "18 000");

            assertThat(desktop.save(form, "25 000").status()).isEqualTo(302);
            Document desktopSaved = desktop.get(MARCH).html();
            assertThat(desktopSaved.selectFirst("#save-success")).isNotNull();
            assertThat(desktopSaved.expectFirst("#row-food .available").text()).isEqualTo("−3 000 ₽");
            Document phoneSaved = phone.get(MARCH).html();
            assertMonth(phoneSaved, "25 000", "39 000", "−1 000");
            assertThat(phoneSaved.expectFirst("#row-food .available").text()).isEqualTo("−3 000 ₽");
            Document repeat = phone.get(EDIT).html();
            assertThat(phone.save(repeat, "25 000").status()).isEqualTo(302);
            assertThat(revision(phone.get(EDIT).html())).isEqualTo(revision(repeat));
            assertMonth(phone.get(MARCH).html(), "25 000", "39 000", "−1 000");
        }
        try (var restarted = start()) {
            assertMonth(signedIn(restarted, "owner-a").get(MARCH).html(), "25 000", "39 000", "−1 000");
            assertMonth(signedIn(restarted, "owner-b").get(MARCH).html(), "6 000", "20 000", "18 000");
        }
    }

    @Test
    void budgetHistoryLinkUsesTheSameCompletedPeriodOnBothMonthScreens() throws Exception {
        try (var app = start()) {
            var mvc = mockMvc(app);
            var owner = signedIn(app, "owner-a");
            for (var month : List.of("2027-01", "2027-03", "2027-04")) {
                var response = mvc.perform(get("/api/v1/budget/income").param("month", month)
                                .principal(() -> "owner-a")
                                .requestAttr(CsrfToken.class.getName(), new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", "fixture")))
                        .andExpect(status().isOk()).andReturn().getResponse();
                var history = response.getHeader("X-Budget-History-Period");
                assertThat(history).isEqualTo(month.equals("2027-01") ? month : "2027-02");
                var html = owner.get("/months/" + month).html();
                assertThat(navigationTarget(html, "history", ".budget-nav a[href^=/history/]")).isEqualTo("/history/" + history);
            }
        }
    }

    private static boolean packagedNavigation() {
        return MarchBudgetTest.class.getResource("/templates/navigation-assets.html") != null;
    }

    private static String navigationTarget(Document html, String target, String fallback) {
        if (packagedNavigation()) {
            return html.expectFirst("#screen").attr("data-" + target);
        }
        return html.expectFirst(fallback).attr("href");
    }

    @Test
    void productNavigationShowsPeerLinksAndMarksTheCurrentSectionOnDeepLinks() throws Exception {
        try (var app = start()) {
            var owner = signedIn(app, "owner-a");
            assertThat(navigationTarget(owner.get("/fire").html(), "month", "nav.product-nav a")).isEqualTo(MARCH);
            var observation = YearMonth.of(2027, 2);
            var investments = app.getBean(InvestmentStore.class);
            assertThat(investments.addAccount("owner-a", "FIRE navigation")).isTrue();
            var fire = app.getBean(FireStore.class);
            long accountId = fire.accounts("owner-a").stream()
                    .filter(account -> account.name().equals("FIRE navigation")).findFirst().orElseThrow().id();
            assertThat(investments.saveMonth("owner-a", accountId, observation,
                    new InvestmentStore.Figures(1000, 0))).isTrue();
            fire.saveAccounts("owner-a", List.of(accountId));
            var budgetPages = List.of(MARCH, "/years/2027", "/settings", "/history/2027-02");
            var budgetLabels = List.of("Месяц", "Итоги", "Настройки", "Ввод истории");
            var budgetLinkTargets = List.of(
                    List.of("/years/2027", "/settings", "/history/2027-02"),
                    List.of(MARCH, "/settings", "/history"),
                    List.of(MARCH, "/years/2027", "/history"),
                    List.of("/", "/years/2027", "/settings"));
            var paths = List.of(MARCH, "/years/2027", "/settings", "/history/2027-02",
                    "/investments/2027-02", "/fire");
            for (String path : paths) {
                var page = owner.get(path);
                assertThat(page.status()).as(path).isEqualTo(200);
                var html = page.html();
                assertThat(html.select("aside")).isEmpty();
                if (packagedNavigation()) {
                    var screen = html.expectFirst("#screen");
                    assertThat(html.select("#root")).hasSize(1);
                    assertThat(html.select(".product-nav, .budget-nav, .app-bar, #interface-language")).isEmpty();
                    assertThat(screen.attr("data-page")).isEqualTo(List.of("month", "year", "settings", "history",
                            "investments", "fire").get(paths.indexOf(path)));
                    assertThat(screen.attr("data-investments"))
                            .isEqualTo(path.startsWith("/investments/") ? path : "/investments");
                    if (budgetPages.contains(path)) {
                        var links = new ArrayList<>(List.of(screen.attr("data-month"), screen.attr("data-year"),
                                "/settings", screen.attr("data-history")));
                        links.remove(budgetPages.indexOf(path));
                        assertThat(links).containsExactlyElementsOf(budgetLinkTargets.get(budgetPages.indexOf(path)));
                    } else {
                        assertThat(screen.attr("data-month")).isEqualTo("/months/2027-02");
                    }
                    continue;
                }
                var sections = html.select("nav.product-nav > a[href]:not([tabindex])");
                assertThat(sections.eachText()).containsExactly("Бюджет", "Инвестиции", "FIRE");
                var currentSection = sections.select("[aria-current]");
                assertThat(currentSection).hasSize(1);
                int budgetPage = budgetPages.indexOf(path);
                if (budgetPage >= 0) {
                    assertThat(currentSection.eachText()).containsExactly("Бюджет");
                    assertThat(currentSection.attr("aria-current")).isEqualTo("location");
                    assertThat(html.select(".budget-nav > *").eachText()).containsExactlyElementsOf(budgetLabels);
                    assertThat(html.select(".budget-nav [aria-current=page]").eachText())
                            .containsExactly(budgetLabels.get(budgetPage));
                    assertThat(html.select(".budget-nav > a[href]:not([aria-current])").eachAttr("href"))
                            .as("Inactive Budget links on %s", path)
                            .containsExactlyElementsOf(budgetLinkTargets.get(budgetPage));
                    assertThat(sections.get(1).attr("href")).isEqualTo("/investments");
                } else {
                    assertThat(currentSection.attr("aria-current")).isEqualTo("page");
                    assertThat(currentSection.attr("href")).isEqualTo(path);
                    assertThat(html.select(".budget-nav")).isEmpty();
                }
                assertThat(sections.get(2).attr("href")).isEqualTo("/fire");
                if (path.equals("/fire")) {
                    String displayedMonth = html.expectFirst("#observation-month time").attr("datetime");
                    assertThat(displayedMonth).isEqualTo(observation.toString());
                    String budgetTarget = sections.get(0).attr("href");
                    assertThat(budgetTarget).isEqualTo("/months/" + displayedMonth);
                    var budget = owner.get(budgetTarget);
                    assertThat(budget.status()).isEqualTo(200);
                    assertThat(budget.html().select("nav.product-nav [aria-current=location]").eachText())
                            .containsExactly("Бюджет");

                    String investmentTarget = sections.get(1).attr("href");
                    assertThat(investmentTarget).isEqualTo("/investments");
                    var redirect = owner.get(investmentTarget);
                    assertThat(redirect.status()).isEqualTo(302);
                    String investmentPath = URI.create(redirect.location()).getPath();
                    assertThat(investmentPath).isEqualTo("/investments/2027-03");
                    var investmentPage = owner.get(investmentPath);
                    assertThat(investmentPage.status()).isEqualTo(200);
                    assertThat(investmentPage.html().select("nav.product-nav [aria-current=page]").eachText())
                            .containsExactly("Инвестиции");
                }
            }
        }
    }

    @Test
    void investmentMonthsKeepOwnerFiguresAndBudgetAcrossSessionsAndRestart() throws Exception {
        String february = "/investments/2027-02";
        String march = "/investments/2027-03";
        try (var app = start()) {
            assertThat(new Browser(app).get(february).status()).isEqualTo(302);
            var desktop = signedIn(app, "owner-a");
            var phone = signedIn(app, "owner-a");
            assertThat(desktop.save(desktop.get(EDIT).html(), Map.of("income", "12345", "contributions", "4567"))
                    .status()).isEqualTo(302);
            assertThat(desktop.get("/investments?year=2027&month=2").status()).isEqualTo(302);

            var addAccount = desktop.get(february).html().expectFirst("#add-investment-account");
            assertThat(addAccount.select("select[name=kind] option").eachText())
                    .containsExactly("Инвестиционный счёт", "Вклад", "Накопительный счёт");
            assertThat(desktop.postForm(addAccount, Map.of("name", "Учебный вклад", "kind", "DEPOSIT")).status())
                    .isEqualTo(302);
            assertThat(desktop.postForm(addAccount, Map.of("name", "Учебные сбережения", "kind", "SAVINGS")).status())
                    .isEqualTo(302);
            assertThat(desktop.postForm(addAccount, Map.of("name", "Учебный брокерский счёт")).status())
                    .isEqualTo(302);
            var duplicate = desktop.postForm(addAccount, Map.of("name", "Учебный вклад", "kind", "SAVINGS"));
            assertThat(duplicate.status()).isEqualTo(422);
            assertThat(duplicate.html().expectFirst("select[name=kind] option[selected]").val()).isEqualTo("SAVINGS");
            assertThat(desktop.postForm(addAccount, Map.of("name", "Недопустимый тип", "kind", "OTHER")).status())
                    .isEqualTo(400);

            var accounts = desktop.get(february).html().select(".investment-account");
            assertThat(accounts.select("legend").eachText())
                    .containsExactly("Учебный вклад", "Учебные сбережения", "Учебный брокерский счёт");
            assertThat(accounts.getFirst().text()).contains("Вклад", "Остаток на конец месяца");
            assertThat(accounts.get(1).text()).contains("Накопительный счёт", "Остаток на конец месяца");
            assertThat(accounts.getLast().text()).contains("Инвестиционный счёт", "Стоимость на конец месяца");
            assertThat(desktop.postForm(accounts.get(1), Map.of("closingValue", "20000", "creditedIncome", "200"))
                    .status()).isEqualTo(302);
            assertInvestmentFigures(accounts.getFirst(), "", "");
            assertThat(accounts.getFirst().text()).contains("Нет записи за этот месяц.");
            var coupon = Map.of("closingValue", "101\u00a0500\u00a0₽", "creditedIncome", "1\u00a0500\u00a0₽");
            assertThat(desktop.postForm(accounts.getFirst(), coupon).status()).isEqualTo(302);
            assertThat(desktop.postForm(accounts.getLast(), Map.of("closingValue", "40000", "creditedIncome", "0"))
                    .status()).isEqualTo(302);

            accounts = phone.get(february).html().select(".investment-account");
            assertInvestmentFigures(accounts.getFirst(), "101 500", "1 500");
            assertInvestmentFigures(accounts.getLast(), "40 000", "0");
            assertThat(accounts.getLast().text()).doesNotContain("Нет записи за этот месяц.");
            for (var unreported : phone.get(march).html().select(".investment-account")) {
                assertInvestmentFigures(unreported, "", "");
                assertThat(unreported.text()).contains("Нет записи за этот месяц.");
            }

            var correction = Map.of("closingValue", "102000", "creditedIncome", "1700");
            assertThat(phone.postForm(accounts.getFirst(), correction).status()).isEqualTo(302);
            assertThat(phone.postForm(accounts.getFirst(), correction).status()).isEqualTo(302);
            var invalid = phone.postForm(accounts.getFirst(), Map.of("closingValue", "103000", "creditedIncome", ""));
            assertThat(invalid.status()).isEqualTo(422);
            assertThat(invalid.html().expectFirst("input[name=creditedIncome][aria-invalid=true]").val()).isEmpty();

            var other = signedIn(app, "owner-b");
            Document otherPage = other.get(february).html();
            assertThat(otherPage.select(".investment-account")).isEmpty();
            assertThat(other.post(accounts.getFirst().attr("action"),
                    Map.of("closingValue", "1", "creditedIncome", "1", "_csrf", csrf(otherPage))).status())
                    .isEqualTo(404);
            assertInvestmentFigures(desktop.get(february).html().expectFirst(".investment-account"), "102 000", "1 700");
            assertThat(app.getBean(JdbcClient.class).sql("SELECT count(*) FROM investment_month")
                    .query(Long.class).single()).isEqualTo(3);
        }
        try (var restarted = start()) {
            var owner = signedIn(restarted, "owner-a");
            var accounts = owner.get(february).html().select(".investment-account");
            assertInvestmentFigures(accounts.getFirst(), "102 000", "1 700");
            assertThat(accounts.getFirst().text()).contains("Вклад");
            assertThat(accounts.get(1).text()).contains("Накопительный счёт");
            assertInvestmentFigures(accounts.get(1), "20 000", "200");
            assertInvestmentFigures(accounts.getLast(), "40 000", "0");
            assertInvestmentFigures(owner.get(march).html().expectFirst(".investment-account"), "", "");
            Document budget = owner.get(EDIT).html();
            assertThat(budget.expectFirst("input[name=income]").val()).isEqualTo("12 345");
            assertThat(budget.expectFirst("input[name=contributions]").val()).isEqualTo("4 567");
            assertMonth(budget, "6 000", "20 000", "18 000");
        }
    }

    @Test
    void investmentReviewComparesCompleteCalendarMonthsAndReadsSavedBudgetContributions() throws Exception {
        String february = "/investments/2027-02";
        String march = "/investments/2027-03";
        try (var app = new SpringApplicationBuilder(FinanceLabApplication.class).profiles("demo")
                .contextFactory(webType -> new GenericWebApplicationContext(new MockServletContext()))
                .run("--spring.datasource.url=jdbc:sqlite:" + directory.resolve("review.sqlite"),
                        "--budget.owner-a-password=fixture-owner-a", "--budget.owner-b-password=fixture-owner-b",
                        "--spring.main.banner-mode=off", "--logging.level.root=WARN")) {
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app).build();
            for (String name : List.of("Вклад", "Брокерский счёт")) {
                mvc.perform(post(february + "/accounts").principal(() -> "owner-a").param("name", name))
                        .andExpect(status().isFound());
            }
            Document blank = reviewPage(mvc, february);
            var accounts = blank.select(".investment-account");
            assertThat(accounts).hasSize(2);
            var first = accounts.getFirst().attr("action");
            var second = accounts.getLast().attr("action");
            mvc.perform(post(first).principal(() -> "owner-a").param("closingValue", "95000").param("creditedIncome", "0"))
                    .andExpect(status().isFound());
            Document incomplete = reviewPage(mvc, february);
            assertThat(incomplete.expectFirst("#portfolio-value").text()).isEqualTo("Нет полной оценки");
            assertThat(incomplete.expectFirst("#portfolio-income").text()).isEqualTo("Нет полного итога");
            assertThat(incomplete.select(".investment-account").getLast().text()).contains("Нет записи за этот месяц.");
            mvc.perform(post(second).principal(() -> "owner-a").param("closingValue", "145000").param("creditedIncome", "0"))
                    .andExpect(status().isFound());
            Document firstMonth = reviewPage(mvc, february);
            assertThat(firstMonth.expectFirst("#portfolio-value").text()).isEqualTo("240 000 ₽");
            assertThat(firstMonth.expectFirst("#portfolio-income").text()).isEqualTo("0 ₽");
            assertThat(firstMonth.expectFirst("#previous-value").text()).isEqualTo("Нет полной оценки");
            assertThat(firstMonth.expectFirst("#value-change").text()).isEqualTo("Нет данных для сравнения");

            mvc.perform(post(first.replace(february, march)).principal(() -> "owner-a")
                            .param("closingValue", "100000").param("creditedIncome", "1000"))
                    .andExpect(status().isFound());
            mvc.perform(post(second.replace(february, march)).principal(() -> "owner-a")
                            .param("closingValue", "160000").param("creditedIncome", "0"))
                    .andExpect(status().isFound());
            for (String contribution : List.of("15000", "0")) {
                Document budgetForm = reviewPage(mvc, EDIT);
                var fields = new LinkedMultiValueMap<String, String>();
                monthFields(budgetForm).forEach(fields::add);
                fields.set("contributions", contribution);
                mvc.perform(post(MARCH).principal(() -> "owner-a").params(fields)).andExpect(status().isFound());

                Document review = reviewPage(mvc, march);
                assertThat(review.expectFirst("#portfolio-value").text()).isEqualTo("260 000 ₽");
                assertThat(review.expectFirst("#previous-value").text()).isEqualTo("240 000 ₽");
                assertThat(review.expectFirst("#value-change").text()).isEqualTo("+20 000 ₽");
                assertThat(review.expectFirst("#value-change").parent().expectFirst("dt").text())
                        .isEqualTo("Изменение стоимости · Февраль 2027 → Март 2027");
                assertThat(review.expectFirst("#portfolio-income").text()).isEqualTo("1 000 ₽");
                assertThat(review.expectFirst("#budget-contributions").text())
                        .isEqualTo(contribution.equals("0") ? "0 ₽" : "15 000 ₽");
                assertInvestmentFigures(review.select(".investment-account").getFirst(), "100 000", "1 000");
                assertInvestmentFigures(review.select(".investment-account").getLast(), "160 000", "0");
            }

            mvc.perform(post(first.replace(february, "/investments/2027-05")).principal(() -> "owner-a")
                            .param("closingValue", "0").param("creditedIncome", "0"))
                    .andExpect(status().isFound());
            mvc.perform(post(second.replace(february, "/investments/2027-05")).principal(() -> "owner-a")
                            .param("closingValue", "0").param("creditedIncome", "0"))
                    .andExpect(status().isFound());
            Document may = reviewPage(mvc, "/investments/2027-05");
            assertThat(may.expectFirst("#portfolio-value").text()).isEqualTo("0 ₽");
            assertThat(may.expectFirst("#value-change").text()).isEqualTo("Нет данных для сравнения");
            assertThat(may.expectFirst("#budget-contributions").text()).isEqualTo("Нет записи в бюджете");

            String april = "/investments/2027-04";
            mvc.perform(post(first.replace(february, april)).principal(() -> "owner-a")
                            .param("closingValue", "100000").param("creditedIncome", "0"))
                    .andExpect(status().isFound());
            Document partialPrior = reviewPage(mvc, "/investments/2027-05");
            assertThat(partialPrior.expectFirst("#portfolio-value").text()).isEqualTo("0 ₽");
            assertThat(partialPrior.expectFirst("#previous-value").text()).isEqualTo("Нет полной оценки");
            assertThat(partialPrior.expectFirst("#value-change").text()).isEqualTo("Нет данных для сравнения");

            mvc.perform(post(second.replace(february, april)).principal(() -> "owner-a")
                            .param("closingValue", "0").param("creditedIncome", "0"))
                    .andExpect(status().isFound());
            Document completePrior = reviewPage(mvc, "/investments/2027-05");
            assertThat(completePrior.expectFirst("#previous-value").text()).isEqualTo("100 000 ₽");
            assertThat(completePrior.expectFirst("#value-change").text()).isEqualTo("−100 000 ₽");
        }
    }

    @Test
    void ac04ReplacesAnIndependentTwentyThousandBaseline() throws Exception {
        try (var app = start()) {
            var owner = signedIn(app, "owner-a");
            assertThat(owner.save(owner.get(EDIT).html(), "20 000").status()).isEqualTo(302);
            Document baseline = owner.get(EDIT).html();
            assertMonth(baseline, "20 000", "34 000", "4 000");
            assertThat(owner.save(baseline, "25 000").status()).isEqualTo(302);
            assertMonth(owner.get(MARCH).html(), "25 000", "39 000", "−1 000");
        }
    }

    @Test
    void allActualsAreValidatedAndReplacedTogetherAgainstPlanningIncome() throws Exception {
        try (var app = start()) {
            var desktop = signedIn(app, "owner-a");
            var phone = signedIn(app, "owner-a");
            Document form = desktop.get(EDIT).html();
            assertThat(form.select(".editor")).hasSize(5);
            Document phoneForm = phone.get(EDIT).html();
            assertThat(form.expectFirst("#percent-food").val()).isEqualTo("6");
            var edits = Map.of("income", "73 001", "contributions", "1 234,50", "amount-food", "25 000,00",
                    "unit-leisure", "percent", "percent-leisure", "112,3455");
            Page invalid = desktop.save(form, edits);
            assertThat(invalid.status()).isEqualTo(422);
            assertThat(invalid.html().expectFirst("#error-contributions").text()).contains("целых рублях");
            assertThat(invalid.html().expectFirst("#income").val()).isEqualTo("73 001");
            assertThat(invalid.html().expectFirst("#percent-leisure").val()).isEqualTo("112,3455");
            assertThat(invalid.html().expectFirst("#amount-leisure").val()).isEqualTo("112 346");
            assertThat(invalid.html().expectFirst("#amount-food").val()).isEqualTo("25 000,00");
            assertThat(invalid.html().expectFirst("#row-food .available").text()).isEqualTo("16 000 ₽");
            assertMonth(phone.get(MARCH).html(), "6 000", "20 000", "18 000");
            assertThat(phone.get(MARCH).html().expectFirst("#actual-income").text()).isEqualTo("50 000 ₽");

            assertThat(desktop.save(invalid.html(), Map.of("contributions", "15 002")).status()).isEqualTo(302);
            Document saved = phone.get(MARCH).html();
            assertMonth(saved, "25 000", "150 346", "−1 000");
            assertThat(saved.expectFirst("#plan-income").text()).isEqualTo("100 000 ₽");
            assertThat(saved.expectFirst("#actual-income").text()).isEqualTo("73 001 ₽");
            assertThat(saved.expectFirst("#actual-contributions").text()).isEqualTo("15 002 ₽");
            assertThat(saved.expectFirst("#row-leisure .actual").text()).isEqualTo("112 346 ₽");
            Page stale = phone.save(phoneForm, Map.of("income", "1", "amount-health", "123"));
            assertThat(stale.status()).isEqualTo(409);
            assertThat(stale.html().expectFirst("#amount-health").val()).isEqualTo("123");
            assertThat(stale.html().expectFirst("#row-health .actual").text()).isEqualTo("0 ₽");
            assertThat(phone.save(phone.get(EDIT).html(), Map.of()).status()).isEqualTo(302);
        }
        try (var app = start()) {
            var phone = signedIn(app, "owner-a");
            Document saved = phone.get(MARCH).html();
            assertMonth(saved, "25 000", "150 346", "−1 000");
            assertThat(saved.expectFirst("#actual-contributions").text()).isEqualTo("15 002 ₽");
            var other = signedIn(app, "owner-b").get(MARCH).html();
            assertThat(other.expectFirst("#actual-contributions").text()).isEqualTo("10 000 ₽");
        }
    }

    @Test
    void formattedMoneyRoundTripsAndHistoryDistinguishesBlankFromExplicitZero() throws Exception {
        try (var app = start()) {
            var owner = signedIn(app, "owner-a");
            Document edit = owner.get(EDIT).html();
            assertThat(edit.expectFirst("#income[data-money]").attr("inputmode")).isEqualTo("decimal");
            assertThat(edit.select("#percent-food[data-money]")).isEmpty();

            var rejected = owner.save(edit, Map.of("income", "30\u00a0000,01\u00a0₽", "contributions", ""));
            assertThat(rejected.status()).isEqualTo(422);
            assertThat(rejected.html().expectFirst("#income").val()).isEqualTo("30\u00a0000,01\u00a0₽");
            assertThat(rejected.html().expectFirst("#contributions").val()).isEmpty();
            assertThat(owner.save(rejected.html(), Map.of("income", "30\u00a0000\u00a0₽",
                    "contributions", "0\u00a0₽")).status()).isEqualTo(302);
            assertThat(owner.get(MARCH).html().expectFirst("#actual-income").text()).isEqualTo("30 000 ₽");
            var malformed = owner.save(owner.get(EDIT).html(), Map.of("income", "1\u00a00003 00\u00a0₽"));
            assertThat(malformed.status()).isEqualTo(422);
            assertThat(malformed.html().expectFirst("#error-income").text()).contains("целых рублях");

            String past = "/history/2026-11";
            Document history = owner.get(past).html();
            var health = history.expectFirst("#amount-health[data-money]");
            assertThat(health.attr("placeholder")).isEqualTo("0");
            assertThat(health.val()).isEmpty();
            assertThat(owner.saveHistory(history, Map.of("amount-health", "0\u00a0₽")).status()).isEqualTo(302);
            Document saved = owner.get(past).html();
            assertThat(saved.expectFirst("#amount-health").val()).isEqualTo("0");
            assertThat(saved.expectFirst("#amount-leisure").val()).isEmpty();
        }
    }

    @Test
    void aFailedCategoryWriteRollsBackTheWholeMonth() throws Exception {
        try (var app = start()) {
            var month = java.time.YearMonth.of(2027, 3);
            var store = app.getBean(MonthStore.class);
            var before = store.read("owner-a", month);
            var fields = MonthActuals.savedFields(before);
            fields.putAll(Map.of("income", "1", "contributions", "2", "amount-food", "3", "amount-travel", "4"));
            var actuals = MonthActuals.parse(before, fields, new HashMap<>());
            app.getBean(JdbcClient.class).sql("""
                    CREATE TRIGGER fail_last_category BEFORE UPDATE OF actual ON category_month
                    WHEN NEW.category = 'travel' BEGIN SELECT RAISE(ABORT, 'test write failure'); END
                    """).update();
            assertThatThrownBy(() -> store.replace("owner-a", month, before, before.figures().revision(), actuals))
                    .isInstanceOf(DataAccessException.class);
            assertThat(store.read("owner-a", month)).isEqualTo(before);
        }
    }

    @Test
    void zeroPlanningIncomeAllowsIndependentActualsInRubles() throws Exception {
        try (var app = start(false)) {
            var owner = signedIn(app, "owner-a");
            var plan = new PlanDraft("0", "incomePercent", "0", List.of(
                    new PlanDraft.Row("", "Покупки", "essential", "amount", "0")));
            assertThat(owner.plan(owner.get("/settings").html(), plan).status()).isEqualTo(204);
            Document form = owner.get(EDIT).html();
            String code = settingsDraft(owner.get("/settings").html()).rows().getFirst().code();
            assertThat(form.expectFirst("#percent-" + code).hasAttr("disabled")).isTrue();
            var invalid = owner.save(form, Map.of("unit-" + code, "percent", "percent-" + code, "10"));
            assertThat(invalid.status()).isEqualTo(422);
            assertThat(invalid.html().expectFirst("#error-percent-" + code).text()).contains("в рублях");
            assertThat(owner.save(form, Map.of("income", "27", "contributions", "5", "amount-" + code, "11"))
                    .status()).isEqualTo(302);
            var saved = owner.get(MARCH).html();
            assertThat(saved.expectFirst("#plan-income").text()).isEqualTo("0 ₽");
            assertThat(saved.expectFirst("#actual-income").text()).isEqualTo("27 ₽");
            assertThat(saved.expectFirst("#spending").text()).isEqualTo("11 ₽");
        }
    }

    @Test
    void reportShowsCommittedYearResultsAndExcludesMarchFromAveragesAndBuffer() throws Exception {
        try (var app = start()) {
            assertThat(new Browser(app).get("/years/2027").status()).isEqualTo(302);
            var owner = signedIn(app, "owner-a");
            var other = signedIn(app, "owner-b");
            String path = navigationTarget(owner.get(MARCH).html(), "year", "[data-year-report]");
            assertThat(path).isEqualTo("/years/2027");
            Page page = owner.get(path);
            assertThat(page.status()).isEqualTo(200);
            Document report = page.html();
            assertThat(report.expectFirst("#average-period").text()).isEqualTo("Март 2026 — Февраль 2027");
            assertThat(report.expectFirst("#buffer-cutoff").text()).contains("1 марта 2027 года");
            assertThat(report.select("#year-income, #year-spending, #year-contributions").eachText())
                    .containsExactly("131 000 ₽", "250 000 ₽", "90 000 ₽");
            assertThat(report.expectFirst("#year-spending-deviation").text()).isEqualTo("−589 000 ₽");
            assertThat(report.select("#average-income .average, #average-spending .average, #average-contributions .average").eachText())
                    .containsExactly("100 000 ₽", "40 250 ₽", "40 000 ₽");
            assertThat(report.expectFirst("#year-buffer").text()).isEqualTo("−5 000 ₽");
            assertThat(report.select("#row-food td").eachText())
                    .containsExactly("288 000 ₽", "54 000 ₽", "−234 000 ₽", "24 000 ₽ 12 из 12 мес.", "−2 000 ₽");
            assertThat(report.select("#year-months tbody tr")).hasSize(12);
            var march = report.expectFirst("#year-months tr:has(a[href='" + MARCH + "'])");
            assertThat(march.select("td").eachText()).containsExactly("50 000 ₽", "20 000 ₽", "10 000 ₽");
            assertThat(report.select("#year-months tbody tr:last-child td").eachText()).containsOnly("0 ₽");

            assertThat(owner.save(owner.get(EDIT).html(), "25 000").status()).isEqualTo(302);
            report = owner.get(path).html();
            assertThat(report.expectFirst("#year-spending").text()).isEqualTo("150 000 ₽");
            assertThat(report.expectFirst("#average-spending .average").text()).isEqualTo("40 250 ₽");
            assertThat(report.expectFirst("#year-buffer").text()).isEqualTo("−5 000 ₽");
            assertThat(report.select("#row-food td").eachText())
                    .containsExactly("288 000 ₽", "73 000 ₽", "−215 000 ₽", "24 000 ₽ 12 из 12 мес.", "−2 000 ₽");
            assertThat(other.get(path).html().expectFirst("#year-spending").text()).isEqualTo("131 000 ₽");

            assertThat(owner.save(owner.get(EDIT).html(), "800 000").status()).isEqualTo(302);
            Document overspent = owner.get(path).html();
            assertThat(overspent.expectFirst("#year-spending-deviation").text()).isEqualTo("+205 000 ₽");
            assertThat(overspent.expectFirst("#row-food .deviation").text()).isEqualTo("+560 000 ₽");
        }
    }

    @Test
    void periodPickersUseAutomaticNavigationAndKeepEditorPrompts() throws Exception {
        try (var app = start()) {
            var owner = signedIn(app, "owner-a");
            for (var route : Map.of(EDIT, "/months", "/history/2027-02", "/history",
                    "/years/2027", "/years", "/investments/2027-03", "/investments").entrySet()) {
                var page = owner.get(route.getKey()).html();
                var picker = page.expectFirst("#period-picker");
                assertThat(page.select("script[defer][src=/period-picker.js]")).hasSize(1);
                assertThat(picker.attr("action")).isEqualTo(route.getValue());
                assertThat(picker.attr("method")).isEqualTo("get");
                assertThat(picker.select("button, input[type=submit]")).isEmpty();
                var year = picker.expectFirst("input[name=year][inputmode=numeric][required]");
                assertThat(year.attr("pattern")).isEqualTo("[0-9]{4}");
                assertThat(year.val()).isEqualTo("2027");
                if (!route.getValue().equals("/years")) {
                    assertThat(picker.select("select[name=month] option")).hasSize(12);
                }
                if (route.getValue().equals("/history")) {
                    assertThat(picker.attr("data-latest-period")).isEqualTo("2027-02");
                }
                if (route.getKey().equals(EDIT) || route.getValue().equals("/history")) {
                    assertThat(page.select("#unsaved-dialog button").eachAttr("value"))
                            .contains("stay", "discard", "save");
                }
            }
        }
    }

    @Test
    void yearProjectsSparseMonthlyRatesWithoutRecordingMissingMonths() {
        try (var app = start(false, "2028-01")) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("""
                    INSERT INTO category_month (owner, period, category, plan, actual) VALUES
                        ('owner-a', '2027-11', 'food', 30000, 25000),
                        ('owner-a', '2027-12', 'food', 30000, 27000),
                        ('owner-b', '2027-01', 'food', 30000, 0),
                        ('owner-b', '2027-07', 'food', 35000, 0)
                    """).update();
            var store = app.getBean(MonthStore.class);
            YearMonth january = YearMonth.of(2028, 1);
            var late = store.readYear("owner-a", 2027, january);
            assertThat(late.spendingPlan()).isEqualTo(BigInteger.valueOf(360000));
            assertThat(late.categories()).singleElement().satisfies(category -> {
                assertThat(category.plan()).isEqualTo(late.spendingPlan());
                assertThat(category.actual()).isEqualTo(BigInteger.valueOf(52000));
                assertThat(category.buffer()).isEqualTo(BigInteger.valueOf(8000));
            });
            assertThat(late.months().getFirst().actuals()).isEqualTo(YearReport.Actuals.ZERO);
            assertThat(store.readYear("owner-b", 2027, january).spendingPlan()).isEqualTo(BigInteger.valueOf(390000));
            assertThat(jdbc.sql("SELECT count(*) FROM category_month").query(Long.class).single()).isEqualTo(4L);
            assertThat(jdbc.sql("SELECT count(*) FROM month_actuals").query(Long.class).single()).isZero();
        }
    }

    @Test
    void yearUsesLatestMonthlyRateBeforeJanuaryWithoutRecordingProjections() {
        try (var app = start(false, "2028-01")) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("""
                    INSERT INTO category_month (owner, period, category, plan, actual) VALUES
                        ('owner-a', '2026-11', 'food', 20000, 20000),
                        ('owner-a', '2026-12', 'food', 30000, 25000),
                        ('owner-a', '2027-07', 'food', 35000, 27000),
                        ('owner-b', '2026-12', 'food', 45000, 45000)
                    """).update();
            var report = app.getBean(MonthStore.class).readYear("owner-a", 2027, YearMonth.of(2028, 1));

            assertThat(report.spendingPlan()).isEqualTo(BigInteger.valueOf(390000));
            assertThat(report.categories()).singleElement().satisfies(category -> {
                assertThat(category.plan()).isEqualTo(report.spendingPlan());
                assertThat(category.actual()).isEqualTo(BigInteger.valueOf(27000));
            });
            assertThat(report.totalBuffer()).isEqualTo(BigInteger.valueOf(13000));
            assertThat(report.months()).filteredOn(month -> month.period().getMonthValue() != 7)
                    .extracting(YearReport.Month::actuals).containsOnly(YearReport.Actuals.ZERO);
            assertThat(jdbc.sql("SELECT count(*) FROM category_month").query(Long.class).single()).isEqualTo(4L);
            assertThat(jdbc.sql("SELECT count(*) FROM month_actuals").query(Long.class).single()).isZero();
        }
    }

    @Test
    void upgradeKeepsAmbiguousLegacyZeroRateUntilOwnerCorrectsIt() throws Exception {
        var december = YearMonth.of(2027, 12);
        try (var app = startCashTest(december.toString())) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("DROP TABLE category_month_inherited_plan").update();
            seedMonth(jdbc, "2027-08", "food", 0, 500, 1);
            seedMonth(jdbc, "2027-11", "food", 30000, 0, 0);
            seedMonth(jdbc, "2027-12", "food", 30000, 0, 0);
        }
        try (var app = startCashTest(december.toString())) {
            var store = app.getBean(MonthStore.class);
            assertThat(store.readYear("owner-a", 2027, december).spendingPlan()).isEqualTo(BigInteger.valueOf(60000));
            var mvc = mockMvc(app);
            var form = reviewPage(mvc, "/history/2027-08").expectFirst("#history-form");
            assertThat(form.expectFirst("#plan-food").val()).isEqualTo("0");
            cashPost(mvc, form, Map.of("plan-food", "30000")).andExpect(status().isFound());
        }
        try (var app = startCashTest(december.toString())) {
            var report = app.getBean(MonthStore.class).readYear("owner-a", 2027, december);
            assertThat(report.spendingPlan()).isEqualTo(BigInteger.valueOf(360000));
            assertThat(report.categories()).singleElement().satisfies(food ->
                    assertThat(food.actual()).isEqualTo(BigInteger.valueOf(500)));
        }
    }

    @Test
    void earlierHistoryDoesNotMoveReservedCategoryInception() throws Exception {
        try (var app = startCashTest("2027-08")) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("""
                    INSERT INTO planning_settings VALUES ('owner-a', '2027-01', 100000, '0/1', 1),
                                                         ('owner-a', '2027-07', 100000, '0/1', 2)
                    """).update();
            jdbc.sql("""
                    INSERT INTO planning_category VALUES
                        ('owner-a', '2027-07', 'health', 'Health', 'essential', 1, 'amount', '1000', 1000)
                    """).update();
            var mvc = mockMvc(app);
            var form = reviewPage(mvc, "/history/2027-06").expectFirst("#history-form");
            assertThat(form.expectFirst("#plan-health").val()).isEmpty();
            cashPost(mvc, form, Map.of("amount-health", "200")).andExpect(status().isFound());
            var year = app.getBean(MonthStore.class).readYear("owner-a", 2027, YearMonth.of(2027, 8));
            assertThat(year.spendingPlan()).isEqualTo(BigInteger.valueOf(6000));
            assertThat(year.categories()).singleElement().satisfies(health -> {
                assertThat(health.plan()).isEqualTo(year.spendingPlan());
                assertThat(health.actual()).isEqualTo(BigInteger.valueOf(200));
            });

            form = reviewPage(mvc, "/history/2027-06").expectFirst("#history-form");
            cashPost(mvc, form, Map.of("plan-health", "1000")).andExpect(status().isFound());
            var updated = app.getBean(MonthStore.class).readYear("owner-a", 2027, YearMonth.of(2027, 8));
            assertThat(updated.spendingPlan()).isEqualTo(BigInteger.valueOf(6000));
            assertThat(updated.categories()).singleElement().satisfies(health -> {
                assertThat(health.plan()).isEqualTo(updated.spendingPlan());
                assertThat(health.actual()).isEqualTo(BigInteger.valueOf(200));
            });
        }
    }

    @Test
    void firstSettingsSaveStartsNewCategoryInItsCreationMonth() {
        YearMonth july = YearMonth.of(2027, 7);
        try (var app = start(false, july.toString())) {
            var draft = new PlanDraft("100000", "fraction", "0/1", List.of(
                    new PlanDraft.Row("", "Books", "essential", "amount", "1000")));
            assertThat(app.getBean(PlanStore.class).save("owner-a", july, 0, PlanCalculator.evaluate(draft))).isTrue();
            var report = app.getBean(MonthStore.class).readYear("owner-a", 2027, july);
            assertThat(report.categories()).singleElement().satisfies(row -> {
                assertThat(row.plan()).isEqualTo(BigInteger.valueOf(6000));
                assertThat(row.actual()).isZero();
                assertThat(row.buffer()).isZero();
            });
            assertThat(report.months().subList(0, 6)).extracting(YearReport.Month::actuals)
                    .containsOnly(YearReport.Actuals.ZERO);
            assertThat(report.spendingPlan()).isEqualTo(BigInteger.valueOf(6000));
            var jdbc = app.getBean(JdbcClient.class);
            assertThat(jdbc.sql("SELECT period FROM category_month")
                    .query(String.class).single()).isEqualTo("2027-07");
            assertThat(jdbc.sql("SELECT count(*) FROM cash_movement").query(Long.class).single()).isZero();

            var store = app.getBean(MonthStore.class);
            var june = july.minusMonths(1);
            var history = store.readHistory("owner-a", june);
            String code = report.categories().getFirst().code();
            assertThat(store.replaceHistory("owner-a", june, history, 0L, 0L,
                    List.of(new MonthStore.HistoricalEdit(code, 1000, 200, true, true)), null)).isTrue();
            var updated = store.readYear("owner-a", 2027, july);
            assertThat(updated.spendingPlan()).isEqualTo(BigInteger.valueOf(6000));
            assertThat(updated.categories().getFirst().actual()).isEqualTo(BigInteger.valueOf(200));
            assertThat(updated.totalBuffer()).isEqualTo(BigInteger.valueOf(800));
        }
    }

    @Test
    void historyFormPreservesEffectiveRateForActualOnlyEntriesAndAcceptsExplicitZero() throws Exception {
        YearMonth july = YearMonth.of(2027, 7);
        YearMonth october = YearMonth.of(2027, 10);
        var draft = new PlanDraft("100000", "fraction", "0/1", List.of(
                new PlanDraft.Row("", "Books", "essential", "amount", "1000")));
        try (var app = start(false, july.toString())) {
            assertThat(app.getBean(PlanStore.class).save("owner-a", july, 0, PlanCalculator.evaluate(draft))).isTrue();
        }

        try (var app = start(false, october.toString())) {
            var owner = signedIn(app, "owner-a");
            var store = app.getBean(MonthStore.class);
            String code = store.readYear("owner-a", 2027, october).categories().getFirst().code();
            String planKey = "plan-" + code;
            String actualKey = "amount-" + code;
            String august = "/history/2027-08";
            var form = owner.get(august).html();
            assertThat(form.expectFirst("#" + planKey).val()).isEmpty();
            assertThat(owner.saveHistory(form, Map.of(actualKey, "200")).status()).isEqualTo(302);
            var report = store.readYear("owner-a", 2027, october);
            assertThat(report.spendingPlan()).isEqualTo(BigInteger.valueOf(6000));
            assertThat(report.categories()).singleElement().satisfies(row -> {
                assertThat(row.plan()).isEqualTo(report.spendingPlan());
                assertThat(row.actual()).isEqualTo(BigInteger.valueOf(200));
            });

            assertThat(owner.saveHistory(owner.get(august).html(), Map.of(planKey, "0")).status()).isEqualTo(302);
            assertThat(owner.saveHistory(owner.get("/history/2027-09").html(),
                    Map.of(actualKey, "100")).status()).isEqualTo(302);
            assertThat(store.readYear("owner-a", 2027, october).spendingPlan()).isEqualTo(BigInteger.valueOf(1000));
        }
    }

    @Test
    void laterActualSavedBeforeHistoricalRateChangeDoesNotEndThatRate() throws Exception {
        YearMonth september = YearMonth.of(2027, 9);
        try (var app = start(false, september.toString())) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("INSERT INTO planning_settings VALUES ('owner-a', '2027-01', 100000, '0/1', 1)").update();
            seedFoodRate(jdbc, "2027-01", 30000);

            var owner = signedIn(app, "owner-a");
            String august = "/history/2027-08";
            String july = "/history/2027-07";
            assertThat(owner.saveHistory(owner.get(august).html(), Map.of("amount-food", "1000")).status())
                    .isEqualTo(302);
            assertThat(owner.saveHistory(owner.get(july).html(), Map.of("plan-food", "35000")).status())
                    .isEqualTo(302);

            var store = app.getBean(MonthStore.class);
            var report = store.readYear("owner-a", 2027, september);
            assertThat(report.spendingPlan()).isEqualTo(BigInteger.valueOf(390000));
            assertThat(report.categories()).singleElement().satisfies(food -> {
                assertThat(food.plan()).isEqualTo(report.spendingPlan());
                assertThat(food.actual()).isEqualTo(BigInteger.valueOf(1000));
            });

            var savedAugust = owner.get(august).html();
            assertThat(savedAugust.expectFirst("#plan-food").val()).isEmpty();
            assertThat(owner.saveHistory(savedAugust, Map.of("amount-food", "1200")).status()).isEqualTo(302);
            assertThat(store.readYear("owner-a", 2027, september).spendingPlan()).isEqualTo(BigInteger.valueOf(390000));

            assertThat(owner.saveHistory(owner.get(august).html(), Map.of("plan-food", "0")).status())
                    .isEqualTo(302);
            assertThat(store.readYear("owner-a", 2027, september).spendingPlan()).isEqualTo(BigInteger.valueOf(215000));
        }
    }

    @Test
    void historyFormBackfillsFirstLegacyRateForEarlierActual() throws Exception {
        YearMonth december = YearMonth.of(2027, 12);
        try (var app = start(false, december.toString())) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("""
                    INSERT INTO planning_settings VALUES ('owner-a', '2027-11', 100000, '0/1', 1)
                    """).update();
            seedFoodRate(jdbc, "2027-11", 30000);
            var owner = signedIn(app, "owner-a");
            var store = app.getBean(MonthStore.class);
            String october = "/history/2027-10";
            var form = owner.get(october).html();
            assertThat(form.expectFirst("#plan-food").val()).isEmpty();
            assertThat(owner.saveHistory(form, Map.of("amount-food", "200")).status()).isEqualTo(302);

            var report = store.readYear("owner-a", 2027, december);
            assertThat(report.spendingPlan()).isEqualTo(BigInteger.valueOf(360000));
            assertThat(report.categories()).singleElement().satisfies(row -> {
                assertThat(row.plan()).isEqualTo(report.spendingPlan());
                assertThat(row.actual()).isEqualTo(BigInteger.valueOf(200));
                assertThat(row.buffer()).isEqualTo(BigInteger.valueOf(-200));
            });
            assertThat(store.read("owner-a", december.minusMonths(1)).categories()).singleElement()
                    .satisfies(row -> assertThat(row.buffer()).isEqualTo(BigInteger.valueOf(-200)));

            assertThat(owner.saveHistory(owner.get(october).html(), Map.of("plan-food", "0")).status())
                    .isEqualTo(302);
            assertThat(store.readYear("owner-a", 2027, december).spendingPlan())
                    .isEqualTo(BigInteger.valueOf(60000));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void backdatedDecemberRateCarriesThroughAlreadyOpenedJanuaryAndTheFollowingYear(int correctionMonth) throws Exception {
        var january = YearMonth.of(2028, 1);
        var current = YearMonth.of(2028, correctionMonth);
        try (var app = startCashTest(january.toString())) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("INSERT INTO planning_settings VALUES ('owner-a', '2027-01', 32000, '0/1', 1)").update();
            jdbc.sql("""
                    INSERT INTO planning_category VALUES
                        ('owner-a','2027-01','travel','Travel','discretionary',1,'fraction','1/1',30000),
                        ('owner-a','2027-01','food','Food','essential',2,'amount','1000',1000),
                        ('owner-a','2027-01','health','Health','essential',3,'amount','1000',1000)
                    """).update();
            var store = app.getBean(MonthStore.class);
            assertThat(store.readYear("owner-a", 2028, january).spendingPlan()).isEqualTo(BigInteger.valueOf(384000));
            var mvc = mockMvc(app);
            var januaryForm = reviewPage(mvc, "/months/2028-01?edit=true").expectFirst("#month-form");
            cashPost(mvc, januaryForm, Map.of("amount-travel", "800")).andExpect(status().isFound());
            var december = reviewPage(mvc, "/history/2027-12").expectFirst("#history-form");
            cashPost(mvc, december, Map.of("plan-travel", "35000", "amount-travel", "24000")).andExpect(status().isFound());
            assertThat(store.read("owner-a", january).categories()).filteredOn(r -> r.code().equals("travel"))
                    .singleElement().satisfies(travel -> assertThat(travel.plan()).isEqualTo(35000L));
        }
        try (var app = startCashTest(current.toString())) {
            var store = app.getBean(MonthStore.class);
            var jdbc = app.getBean(JdbcClient.class);
            var mvc = mockMvc(app);
            var form = reviewPage(mvc, "/history/2027-12").expectFirst("#history-form");
            cashPost(mvc, form, Map.of("amount-food", "24000", "amount-health", "0")).andExpect(status().isFound());
            assertThat(store.readYear("owner-a", 2028, january).categories()).filteredOn(r -> r.code().equals("travel"))
                    .singleElement().satisfies(r -> assertThat(r.plan()).isEqualTo(BigInteger.valueOf(420000)));
            assertThat(store.read("owner-a", current).categories()).filteredOn(r -> r.code().equals("travel")).singleElement()
                    .satisfies(travel -> {
                        assertThat(travel.plan()).isEqualTo(35000L);
                        assertThat(travel.buffer()).isEqualTo(BigInteger.valueOf(correctionMonth == 1 ? 11000 : 40200));
                    });
            assertThat(jdbc.sql("""
                    SELECT plan, actual FROM category_month WHERE owner = 'owner-a'
                      AND period = '2028-01' AND category = 'travel'
                    """).query((rs, row) -> List.of(rs.getLong(1), rs.getLong(2))).single())
                    .containsExactly(30000L, 800L);
        }
        try (var app = startCashTest("2029-01")) {
            var report = app.getBean(MonthStore.class).readYear("owner-a", 2029, YearMonth.of(2029, 1));
            assertThat(report.categories()).filteredOn(r -> r.code().equals("travel"))
                    .singleElement().satisfies(r -> assertThat(r.plan()).isEqualTo(BigInteger.valueOf(420000)));
        }
    }

    @ParameterizedTest
    @CsvSource({"false, none", "true, none", "true, unchanged", "true, rename"})
    void decemberOverrideSurvivesAutomaticEssentialRateRefresh(boolean backdated, String januaryEdit) throws Exception {
        boolean saveJanuarySettings = !januaryEdit.equals("none");
        var january = YearMonth.of(2028, 1);
        try (var app = startCashTest(saveJanuarySettings ? "2028-01" : "2028-02")) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("INSERT INTO planning_settings VALUES ('owner-a', '2027-01', 30000, ?, 1)")
                    .param(saveJanuarySettings ? "1/1" : "0/1").update();
            seedFoodRate(jdbc, "2027-01", 30000);
            var mvc = mockMvc(app);
            if (backdated) {
                seedMonth(jdbc, "2027-12", "food", 30000, 12000, 1);
                jdbc.sql("INSERT INTO category_month_inherited_plan VALUES ('owner-a', '2027-12', 'food')")
                        .update();
                assertFood(reviewPage(mvc, "/months/2028-01"), "1 000", "18 000");
                if (saveJanuarySettings) {
                    var plans = app.getBean(PlanStore.class);
                    var settings = plans.read("owner-a", january);
                    var draft = settings.draft();
                    var row = draft.rows().getFirst();
                    String name = januaryEdit.equals("rename") ? "Groceries" : row.name();
                    var edited = new PlanDraft.Row(row.code(), name, row.group(), row.unit(), row.value());
                    draft = new PlanDraft(draft.income(), draft.targetUnit(), draft.targetValue(), List.of(edited));
                    var save = new SettingsController.Save(january.toString(), settings.revision(), draft);
                    mvc.perform(post("/settings").principal(() -> "owner-a")
                            .contentType("application/json").content(JSON.writeValueAsString(save)))
                            .andExpect(status().isNoContent());
                    assertThat(plans.read("owner-a", january).draft().rows().getFirst().name()).isEqualTo(name);
                }
            } else {
                seedMonth(jdbc, "2027-12", "food", 35000, 24000, 1);
                assertFood(reviewPage(mvc, "/months/2028-01"), "35 000", "11 000");
            }
            var form = reviewPage(mvc, "/history/2027-12").expectFirst("#history-form");
            cashPost(mvc, form, Map.of("plan-food", "35000", "amount-food", "24000")).andExpect(status().isFound());
            var december = reviewPage(mvc, "/months/2027-12");
            assertFood(december, "35 000", "0");
            assertThat(december.expectFirst("#row-food .actual").text()).isEqualTo("24 000 ₽");
            assertFood(reviewPage(mvc, "/months/2028-01"), "35 000", "11 000");
            var report = app.getBean(MonthStore.class).readYear("owner-a", 2028, january);
            assertThat(report.spendingPlan()).isEqualTo(BigInteger.valueOf(420000));
            assertThat(report.categories()).singleElement().satisfies(food -> {
                assertThat(food.plan()).isEqualTo(report.spendingPlan());
                assertThat(food.actual()).isZero();
            });
            assertThat(report.totalBuffer()).isEqualTo(BigInteger.valueOf(11000));
            assertThat(jdbc.sql("SELECT period FROM category_month").query(String.class).single()).isEqualTo("2027-12");
            assertThat(jdbc.sql("SELECT amount FROM cash_movement").query(Long.class).list())
                    .containsExactlyElementsOf(backdated ? List.of(-12000L) : List.of());
        }
        if (januaryEdit.equals("rename")) {
            try (var restarted = startCashTest(january.toString())) {
                var food = restarted.getBean(MonthStore.class).read("owner-a", january).categories().getFirst();
                assertThat(food.name()).isEqualTo("Groceries");
                assertThat(food.plan()).isEqualTo(35000);
                assertThat(food.buffer()).isEqualTo(BigInteger.valueOf(11000));
                assertThat(food.actualRecorded()).isFalse();
            }
        }
    }

    @Test
    void historyOnlyCategoryCanBeEditedAfterOpeningTheNextYear() throws Exception {
        try (var app = startCashTest("2028-01")) {
            var jdbc = app.getBean(JdbcClient.class);
            seedMonth(jdbc, "2027-11", "food", 30000, 30000, 0);
            var mvc = mockMvc(app);
            assertFood(reviewPage(mvc, "/months/2028-01"), "30 000", "0");
            var form = reviewPage(mvc, "/history/2027-12").expectFirst("#history-form");
            assertThat(form.expectFirst("#plan-food").val()).isEmpty();
            assertThat(form.expectFirst("#amount-food").val()).isEmpty();
            cashPost(mvc, form, Map.of("plan-food", "35000", "amount-food", "24000")).andExpect(status().isFound());
            assertFood(reviewPage(mvc, "/months/2027-12"), "35 000", "0");
            assertFood(reviewPage(mvc, "/months/2028-01"), "35 000", "11 000");
            var year = app.getBean(MonthStore.class).readYear("owner-a", 2028, YearMonth.of(2028, 1));
            assertThat(year.spendingPlan()).isEqualTo(BigInteger.valueOf(420000));
            assertThat(year.categories()).singleElement().satisfies(food -> assertThat(food.actual()).isZero());
            assertThat(jdbc.sql("SELECT period FROM category_month ORDER BY period").query(String.class).list())
                    .containsExactly("2027-11", "2027-12");
            assertThat(jdbc.sql("SELECT period, amount FROM cash_movement").query((rs, row) ->
                    List.of(rs.getString("period"), rs.getString("amount"))).single())
                    .containsExactly("2027-12", "-24000");
        }
    }

    @Test
    void editingIncomeKeepsAnUntouchedHistoryOnlyCategoryProjected() throws Exception {
        try (var app = startCashTest("2028-01")) {
            var jdbc = app.getBean(JdbcClient.class);
            seedMonth(jdbc, "2027-12", "travel", 35000, 24000, 0);
            var mvc = mockMvc(app);
            var form = reviewPage(mvc, "/months/2028-01?edit=true").expectFirst("#month-form");
            assertThat(form.expectFirst("#row-travel .plan").text()).isEqualTo("35 000 ₽");
            assertThat(form.expectFirst("#row-travel .buffer").text()).isEqualTo("11 000 ₽");
            assertThat(form.expectFirst("#amount-travel").val()).isEmpty();
            cashPost(mvc, form, Map.of("income", "1000")).andExpect(status().isFound());
            assertThat(jdbc.sql("SELECT count(*) FROM category_month WHERE owner = 'owner-a' AND period = '2028-01'")
                    .query(Integer.class).single()).isZero();
            var report = app.getBean(MonthStore.class).readYear("owner-a", 2028, YearMonth.of(2028, 2));
            assertThat(report.totalBuffer()).isEqualTo(BigInteger.valueOf(11000));
        }
    }

    @Test
    void sameMonthSettingsPreserveExplicitRatesAndTheHistoryForm() throws Exception {
        var january = YearMonth.of(2028, 1);
        try (var app = startCashTest("2028-02")) {
            app.getBean(JdbcClient.class).sql("""
                    INSERT INTO category_month (owner, period, category, plan, actual) VALUES
                        ('owner-a', '2028-01', 'food', 0, 2300), ('owner-a', '2028-01', 'health', 1000, 100)
                    """).update();
            var settings = new PlanDraft("100000", "fraction", "0/1", List.of(
                    new PlanDraft.Row("food", "Food", "essential", "amount", "30000"),
                    new PlanDraft.Row("health", "Health", "essential", "amount", "2000")));
            assertThat(app.getBean(PlanStore.class).save("owner-a", january, 0,
                    PlanCalculator.evaluate(settings))).isTrue();
            var report = app.getBean(MonthStore.class).readYear("owner-a", 2028, january.plusMonths(1));
            assertThat(report.spendingPlan()).isEqualTo(BigInteger.valueOf(12000));
            var mvc = mockMvc(app);
            var form = reviewPage(mvc, "/history/2028-01").expectFirst("#history-form");
            assertThat(form.expectFirst("#plan-food").val()).isEqualTo("0");
            assertThat(form.expectFirst("#plan-health").val().replace("\u00a0", "")).isEqualTo("1000");
            assertThat(form.expectFirst("#amount-food").val().replace("\u00a0", "")).isEqualTo("2300");
        }
    }

    @Test
    void savingDecemberSettingsPreservesLaterExplicitLegacyRates() {
        var december = YearMonth.of(2027, 12);
        try (var app = start(false, december.toString())) {
            var jdbc = app.getBean(JdbcClient.class);
            seedMonth(jdbc, "2028-01", "food", 0, 2300, 0);
            seedMonth(jdbc, "2028-07", "food", 1000, 100, 0);
            var settings = new PlanDraft("100000", "fraction", "0/1", List.of(
                    new PlanDraft.Row("food", "Food", "essential", "amount", "30000")));
            assertThat(app.getBean(PlanStore.class).save("owner-a", december, 0,
                    PlanCalculator.evaluate(settings))).isTrue();
            var year = app.getBean(MonthStore.class).readYear("owner-a", 2028, december);
            assertThat(year.spendingPlan()).isEqualTo(BigInteger.valueOf(6000));
            assertThat(year.categories()).singleElement().satisfies(food ->
                    assertThat(food.actual()).isEqualTo(BigInteger.valueOf(2400)));
        }
    }

    @Test
    void januaryRolloverAndHistoryCorrectionPreserveExplicitLegacyZero() throws Exception {
        YearMonth january = YearMonth.of(2028, 1);
        try (var app = start(false, january.toString())) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("INSERT INTO planning_settings VALUES ('owner-a', '2027-12', 100000, '0/1', 1)").update();
            seedFoodRate(jdbc, "2027-12", 30000);
            seedMonth(jdbc, "2027-12", "food", 30000, 120000, 0);
            seedMonth(jdbc, "2028-01", "food", 0, 2300, 0);

            var store = app.getBean(MonthStore.class);
            assertThat(store.readYear("owner-a", 2028, january).spendingPlan()).isZero();

            var owner = signedIn(app, "owner-a");
            String december = "/history/2027-12";
            assertThat(owner.saveHistory(owner.get(december).html(), Map.of("amount-food", "144000")).status())
                    .isEqualTo(302);
            assertThat(app.getBean(PlanStore.class).read("owner-a", january).draft().rows())
                    .singleElement().satisfies(food -> assertThat(food.value()).isEqualTo("12000"));

            var report = store.readYear("owner-a", 2028, january);
            assertThat(report.categories()).singleElement().satisfies(food -> {
                assertThat(food.plan()).isZero();
                assertThat(food.actual()).isEqualTo(BigInteger.valueOf(2300));
            });
            assertThat(report.spendingPlan()).isZero();
            assertThat(jdbc.sql("""
                    SELECT plan, actual FROM category_month
                     WHERE owner = 'owner-a' AND period = '2028-01' AND category = 'food'
                    """).query((rs, i) -> List.of(rs.getLong(1), rs.getLong(2))).single())
                    .containsExactly(0L, 2300L);
        }
    }

    @Test
    void laterSettingsCannotEraseAnEarlierLegacyPlan() {
        try (var app = start(false, "2028-01")) {
            var jdbc = app.getBean(JdbcClient.class);
            seedMonth(jdbc, "2027-11", "food", 30000, 100, 0);
            seedMonth(jdbc, "2027-12", "food", 30000, 150, 0);
            jdbc.sql("""
                    INSERT INTO planning_settings VALUES
                      ('owner-a', '2027-05', 100000, '0/1', 1), ('owner-a', '2028-01', 100000, '0/1', 2)
                    """).update();
            seedFoodRate(jdbc, "2028-01", 32000);
            var report = app.getBean(MonthStore.class).readYear("owner-a", 2027, YearMonth.of(2028, 1));
            assertThat(report.spendingPlan()).isEqualTo(BigInteger.valueOf(360000));
        }
    }

    @Test
    void projectsRatesThroughTheLastSupportedDecember() {
        try (var app = start(false, "2027-03")) {
            app.getBean(JdbcClient.class).sql("""
                    INSERT INTO category_month (owner, period, category, plan, actual)
                    VALUES ('owner-a', '9999-11', 'food', 30000, 0), ('owner-a', '9999-12', 'food', 35000, 0)
                    """).update();
            var report = app.getBean(MonthStore.class).readYear("owner-a", 9999, YearMonth.of(2027, 3));
            assertThat(report.spendingPlan()).isEqualTo(BigInteger.valueOf(365000));
        }
    }

    @Test
    void historicalRateSupersedesOlderSettingsUntilTheNextDatedRate() throws Exception {
        try (var app = startCashTest("2027-08")) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("""
                    INSERT INTO planning_settings VALUES ('owner-a', '2027-01', 100000, '0/1', 1)
                    """).update();
            seedFoodRate(jdbc, "2027-01", 30000);
            seedMonth(jdbc, "2027-07", "food", 35000, 27000, 0);
            var year = app.getBean(MonthStore.class).readYear("owner-a", 2027, YearMonth.of(2027, 12));
            assertThat(year.spendingPlan()).isEqualTo(BigInteger.valueOf(390000));

            var mvc = mockMvc(app);
            var form = reviewPage(mvc, "/months/2027-08?edit=true");
            var fields = monthFields(form);
            fields.put("amount-food", "1000");
            var request = post("/months/2027-08").principal(() -> "owner-a");
            fields.forEach(request::param);
            mvc.perform(request).andExpect(status().isFound());
            assertThat(jdbc.sql("SELECT plan FROM category_month WHERE owner = 'owner-a' AND period = '2027-08'")
                    .query(Long.class).single()).isEqualTo(35000L);
            assertThat(app.getBean(MonthStore.class).readYear("owner-a", 2027, YearMonth.of(2027, 8)).spendingPlan())
                    .isEqualTo(BigInteger.valueOf(390000));
        }
    }

    @Test
    void monthlyCategoryRateContinuesAcrossAnotherCategorySettingsAndJanuary() {
        YearMonth december = YearMonth.of(2027, 12);
        try (var app = start(false, december.toString())) {
            var jdbc = app.getBean(JdbcClient.class);
            seedMonth(jdbc, "2027-11", "food", 30000, 24000, 0);
            var draft = new PlanDraft("100000", "fraction", "0/1", List.of(
                    new PlanDraft.Row("", "Books", "essential", "amount", "1000")));
            assertThat(app.getBean(PlanStore.class).save("owner-a", december, 0, PlanCalculator.evaluate(draft))).isTrue();
            var store = app.getBean(MonthStore.class);
            var year = store.readYear("owner-a", 2027, december);
            assertThat(year.spendingPlan()).isEqualTo(BigInteger.valueOf(361000));
            assertThat(year.categories()).filteredOn(row -> row.code().equals("food")).singleElement()
                    .satisfies(food -> assertThat(food.plan()).isEqualTo(BigInteger.valueOf(360000)));
            var next = store.readYear("owner-a", 2028, december.plusMonths(1));
            assertThat(next.spendingPlan()).isEqualTo(BigInteger.valueOf(372000));
            assertThat(jdbc.sql("SELECT count(*) FROM category_month").query(Integer.class).single()).isEqualTo(2);
        }
    }

    @Test
    void januaryCopyPreservesLaterHistoricalRateForTheSameCategory() {
        YearMonth january = YearMonth.of(2028, 1);
        YearMonth february = january.plusMonths(1);
        try (var app = start(false, february.toString())) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("INSERT INTO planning_settings VALUES ('owner-a', '2027-01', 30000, '0/1', 1)").update();
            jdbc.sql("""
                    INSERT INTO planning_category VALUES
                        ('owner-a', '2027-01', 'leisure', 'Leisure', 'discretionary', 1, 'fraction', '1/1', 30000)
                    """).update();
            seedMonth(jdbc, "2027-12", "leisure", 35000, 24000, 0);

            var store = app.getBean(MonthStore.class);
            var report = store.readYear("owner-a", 2028, january);
            assertThat(report.spendingPlan()).isEqualTo(BigInteger.valueOf(420000));
            assertThat(report.categories()).singleElement().satisfies(leisure -> {
                assertThat(leisure.plan()).isEqualTo(report.spendingPlan());
                assertThat(leisure.actual()).isZero();
            });
            assertThat(report.totalBuffer()).isEqualTo(BigInteger.valueOf(35000 - 24000));
            assertThat(jdbc.sql("SELECT count(*) FROM category_month").query(Integer.class).single()).isEqualTo(1);

            var plans = app.getBean(PlanStore.class);
            var settings = plans.read("owner-a", january);
            assertThat(plans.save("owner-a", january, settings.revision(),
                    PlanCalculator.evaluate(settings.draft()))).isTrue();
            assertThat(store.read("owner-a", january).totalPlan()).isEqualTo(BigInteger.valueOf(35000));
            var afterSave = store.readYear("owner-a", 2028, february);
            assertThat(afterSave.spendingPlan()).isEqualTo(BigInteger.valueOf(420000));
            assertThat(afterSave.totalBuffer()).isEqualTo(BigInteger.valueOf(11000));
            assertThat(store.read("owner-a", february).categories()).singleElement()
                    .satisfies(leisure -> assertThat(leisure.buffer()).isEqualTo(BigInteger.valueOf(11000)));

            settings = plans.read("owner-a", january);
            var draft = settings.draft();
            var fixed = new PlanDraft(draft.income(), draft.targetUnit(), draft.targetValue(),
                    List.of(new PlanDraft.Row("leisure", "Leisure", "essential", "amount", "30000")));
            var fixedPlan = PlanCalculator.evaluate(fixed);
            assertThat(fixedPlan.error()).isNull();
            assertThat(plans.save("owner-a", january, settings.revision(), fixedPlan)).isTrue();
            assertThat(store.read("owner-a", january).totalPlan()).isEqualTo(BigInteger.valueOf(30000));
            assertThat(store.readYear("owner-a", 2028, january).spendingPlan()).isEqualTo(BigInteger.valueOf(360000));

            settings = plans.read("owner-a", january);
            draft = settings.draft();
            var changed = new PlanDraft(draft.income(), draft.targetUnit(), draft.targetValue(),
                    List.of(draft.rows().getFirst().withValue("amount", "28000")));
            assertThat(plans.save("owner-a", january, settings.revision(), PlanCalculator.evaluate(changed))).isTrue();
            assertThat(store.read("owner-a", january).totalPlan()).isEqualTo(BigInteger.valueOf(28000));
            assertThat(store.readYear("owner-a", 2028, january).spendingPlan())
                    .isEqualTo(BigInteger.valueOf(336000));
        }
    }

    @Test
    void firstKnownRateProjectsBackToRecordedCategoryStart() {
        var december = YearMonth.of(2027, 12);
        try (var app = startCashTest(december.toString())) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("INSERT INTO category_plan_inception VALUES ('owner-a', 'health', '2027-07')").update();
            seedMonth(jdbc, "2027-11", "health", 1000, 250, 1);

            var year = app.getBean(MonthStore.class).readYear("owner-a", 2027, december);
            assertThat(year.spendingPlan()).isEqualTo(BigInteger.valueOf(6000));
            assertThat(year.categories()).singleElement().satisfies(row -> {
                assertThat(row.plan()).isEqualTo(year.spendingPlan());
                assertThat(row.actual()).isEqualTo(BigInteger.valueOf(250));
            });
            assertThat(year.totalBuffer()).isEqualTo(BigInteger.valueOf(750));
            assertThat(jdbc.sql("SELECT period FROM category_month").query(String.class).single()).isEqualTo("2027-11");
        }
    }

    @Test
    void februarySettingsChangePreservesAnotherCategoryInheritedRate() {
        YearMonth february = YearMonth.of(2028, 2);
        try (var app = start(false, february.toString())) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("INSERT INTO planning_settings VALUES ('owner-a', '2027-01', 31000, '0/1', 1)").update();
            jdbc.sql("""
                    INSERT INTO planning_category VALUES
                        ('owner-a', '2027-01', 'leisure', 'Leisure', 'discretionary', 1, 'fraction', '1/1', 30000),
                        ('owner-a', '2027-01', 'food', 'Food', 'essential', 2, 'annual', '12000', 1000)
                    """).update();
            seedMonth(jdbc, "2027-12", "leisure", 35000, 24000, 0);

            var plans = app.getBean(PlanStore.class);
            var settings = plans.read("owner-a", february);
            var draft = settings.draft();
            var changed = new PlanDraft(draft.income(), draft.targetUnit(), draft.targetValue(),
                    draft.rows().stream().map(row -> row.code().equals("food")
                            ? row.withValue("annual", "12001") : row).toList());
            var preview = PlanCalculator.evaluate(changed);
            assertThat(preview.error()).isNull();
            assertThat(plans.save("owner-a", february, settings.revision(), preview)).isTrue();

            var store = app.getBean(MonthStore.class);
            assertThat(store.read("owner-a", february).categories()).filteredOn(row -> row.code().equals("leisure"))
                    .singleElement().satisfies(leisure -> {
                        assertThat(leisure.plan()).isEqualTo(35000);
                        assertThat(leisure.actualRecorded()).isFalse();
                        assertThat(leisure.buffer()).isEqualTo(BigInteger.valueOf(11000));
                    });
            var report = store.readYear("owner-a", 2028, february);
            assertThat(report.categories()).filteredOn(row -> row.code().equals("leisure")).singleElement()
                    .satisfies(leisure -> assertThat(leisure.plan()).isEqualTo(BigInteger.valueOf(420000)));
            assertThat(report.spendingPlan()).isEqualTo(BigInteger.valueOf(432000));
            assertThat(jdbc.sql("SELECT period FROM category_month WHERE owner = 'owner-a' AND category = 'leisure'")
                    .query(String.class).list()).containsExactly("2027-12");
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 4})
    void legacyJanuarySavesPreserveStoredRateUntilCorrectedInHistory(int januaryRevision) throws Exception {
        YearMonth january = YearMonth.of(2028, 1);
        try (var app = startCashTest(january.toString())) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("""
                    INSERT INTO planning_settings VALUES
                        ('owner-a', '2027-01', 30000, '0/1', 1),
                        ('owner-a', '2028-01', 30000, '0/1', ?)
                    """).param(januaryRevision).update();
            jdbc.sql("""
                    INSERT INTO planning_category VALUES
                        ('owner-a', '2027-01', 'leisure', 'Leisure', 'discretionary', 1, 'fraction', '1/1', 30000),
                        ('owner-a', '2028-01', 'leisure', 'Leisure', 'discretionary', 1, 'fraction', '1/1', 30000)
                    """).update();
            seedMonth(jdbc, "2027-12", "leisure", 35000, 24000, 0);
            seedMonth(jdbc, "2028-01", "leisure", 30000, 0, 0);

            jdbc.sql("DROP TABLE planning_category_rollover_copy").update();
        }
        var february = january.plusMonths(1);
        try (var app = startCashTest(february.toString())) {
            assertLegacyJanuaryRate(app.getBean(MonthStore.class), january, february);
        }
        try (var app = startCashTest(february.toString())) {
            assertLegacyJanuaryRate(app.getBean(MonthStore.class), january, february);
            assertThat(app.getBean(JdbcClient.class).sql("SELECT actual FROM category_month WHERE owner = 'owner-a' ORDER BY period")
                    .query(Long.class).list()).containsExactly(24000L, 0L);
            var mvc = mockMvc(app);
            var form = reviewPage(mvc, "/history/2028-01").expectFirst("#history-form");
            assertThat(form.expectFirst("#plan-leisure").val().replace("\u00a0", "")).isEqualTo("30000");
            assertThat(form.expectFirst("#amount-leisure").val()).isEmpty();
            cashPost(mvc, form, Map.of("plan-leisure", "35000")).andExpect(status().isFound());
        }
        try (var app = startCashTest(february.toString())) {
            var store = app.getBean(MonthStore.class);
            assertThat(store.read("owner-a", january).totalPlan()).isEqualTo(BigInteger.valueOf(35000));
            assertThat(store.readYear("owner-a", 2028, february).spendingPlan()).isEqualTo(BigInteger.valueOf(420000));
            var jdbc = app.getBean(JdbcClient.class);
            assertThat(jdbc.sql("SELECT actual FROM category_month WHERE owner = 'owner-a' ORDER BY period")
                    .query(Long.class).list()).containsExactly(24000L, 0L);
            assertThat(store.read("owner-a", january).categories()).singleElement()
                    .satisfies(row -> assertThat(row.actualRecorded()).isFalse());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void backdatedDecemberOverrideReplacesRecalculatedLegacyJanuaryRateAfterUpgrade(boolean hasSnapshotMarkers) throws Exception {
        var january = YearMonth.of(2028, 1);
        try (var app = startCashTest(january.toString())) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("""
                    INSERT INTO planning_settings VALUES
                        ('owner-a', '2027-01', 30000, '0/1', 1),
                        ('owner-a', '2028-01', 30000, '0/1', 2)
                    """).update();
            jdbc.sql("""
                    INSERT INTO planning_category VALUES
                        ('owner-a', '2027-01', 'food', 'Food', 'essential', 1, 'amount', '30000', 30000),
                        ('owner-a', '2028-01', 'food', 'Food', 'essential', 1, 'amount', '1000', 1000)
                    """).update();
            seedMonth(jdbc, "2027-12", "food", 30000, 12000, 1);
            jdbc.sql("DROP TABLE planning_automatic_category_rate").update();
            if (hasSnapshotMarkers) {
                jdbc.sql("CREATE TABLE planning_automatic_rollover (owner TEXT, since TEXT, PRIMARY KEY (owner, since))").update();
                jdbc.sql("INSERT INTO planning_automatic_rollover VALUES ('owner-a', '2028-01')").update();
            } else {
                jdbc.sql("DROP TABLE planning_category_rollover_copy").update();
            }
        }
        try (var app = startCashTest(january.toString())) {
            var mvc = mockMvc(app);
            assertFood(reviewPage(mvc, "/months/2028-01"), "1 000", "18 000");

            var form = reviewPage(mvc, "/history/2027-12").expectFirst("#history-form");
            cashPost(mvc, form, Map.of("plan-food", "35000", "amount-food", "24000")).andExpect(status().isFound());

            assertFood(reviewPage(mvc, "/months/2028-01"), "35 000", "11 000");
            var report = app.getBean(MonthStore.class).readYear("owner-a", 2028, january);
            assertThat(report.spendingPlan()).isEqualTo(BigInteger.valueOf(420000));
            assertThat(report.totalBuffer()).isEqualTo(BigInteger.valueOf(11000));
            assertThat(report.categories()).singleElement().satisfies(food -> {
                assertThat(food.plan()).isEqualTo(report.spendingPlan());
                assertThat(food.actual()).isZero();
            });
            var jdbc = app.getBean(JdbcClient.class);
            assertThat(jdbc.sql("SELECT period FROM category_month WHERE owner = 'owner-a'")
                    .query(String.class).single()).isEqualTo("2027-12");
            assertThat(jdbc.sql("SELECT amount FROM cash_movement WHERE owner = 'owner-a'")
                    .query(Long.class).single()).isEqualTo(-12000L);
        }
    }

    @Test
    void untouchedLegacyJanuaryCopyUsesDecemberOverride() throws Exception {
        YearMonth january = YearMonth.of(2028, 1);
        try (var app = startCashTest(january.toString())) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("""
                    INSERT INTO planning_settings VALUES
                        ('owner-a', '2027-01', 30000, '0/1', 1),
                        ('owner-a', '2028-01', 30000, '0/1', 2)
                    """).update();
            jdbc.sql("""
                    INSERT INTO planning_category VALUES
                        ('owner-a', '2027-01', 'leisure', 'Leisure', 'discretionary', 1, 'fraction', '1/1', 30000),
                        ('owner-a', '2028-01', 'leisure', 'Leisure', 'discretionary', 1, 'fraction', '1/1', 30000)
                    """).update();
            seedMonth(jdbc, "2027-12", "leisure", 35000, 24000, 0);

            jdbc.sql("DROP TABLE planning_category_rollover_copy").update();
        }
        try (var app = startCashTest(january.toString())) {
            var jdbc = app.getBean(JdbcClient.class);
            var store = app.getBean(MonthStore.class);
            assertThat(store.read("owner-a", january).totalPlan()).isEqualTo(BigInteger.valueOf(35000));
            var year = store.readYear("owner-a", 2028, january);
            assertThat(year.spendingPlan()).isEqualTo(BigInteger.valueOf(420000));
            assertThat(year.totalBuffer()).isEqualTo(BigInteger.valueOf(11000));
            assertThat(jdbc.sql("SELECT period FROM category_month").query(String.class).single()).isEqualTo("2027-12");
            var mvc = mockMvc(app);
            var form = reviewPage(mvc, "/months/2028-01?edit=true").expectFirst("#month-form");
            cashPost(mvc, form, Map.of("amount-leisure", "800")).andExpect(status().isFound());
            assertThat(store.readYear("owner-a", 2028, january).spendingPlan()).isEqualTo(BigInteger.valueOf(420000));

            jdbc.sql("DELETE FROM category_month WHERE owner = 'owner-a' AND period = '2028-01'").update();

            seedMonth(jdbc, "2028-01", "leisure", 0, 0, 0);
            assertThat(store.read("owner-a", january).totalPlan()).isZero();
            assertThat(store.readYear("owner-a", 2028, january).spendingPlan()).isZero();
        }
    }

    @Test
    void januaryReportShowsHistoryOnlyCategoryWithoutRecordingTheProjection() {
        YearMonth january = YearMonth.of(2028, 1);
        try (var app = start(false, january.toString())) {
            var jdbc = app.getBean(JdbcClient.class);
            seedMonth(jdbc, "2027-12", "food", 35000, 24000, 0);

            var store = app.getBean(MonthStore.class);
            assertThat(store.read("owner-a", january).categories()).singleElement().satisfies(food -> {
                assertThat(food.code()).isEqualTo("food");
                assertThat(food.plan()).isEqualTo(35000);
                assertThat(food.actual()).isZero();
                assertThat(food.actualRecorded()).isFalse();
                assertThat(food.buffer()).isEqualTo(BigInteger.valueOf(11000));
            });
            var year = store.readYear("owner-a", 2028, january);
            assertThat(year.spendingPlan()).isEqualTo(BigInteger.valueOf(420000));
            assertThat(year.totalBuffer()).isEqualTo(BigInteger.valueOf(11000));
            assertThat(jdbc.sql("SELECT period FROM category_month").query(String.class).single()).isEqualTo("2027-12");
            for (String table : List.of("month_actuals", "planning_category", "cash_movement")) {
                assertThat(jdbc.sql("SELECT count(*) FROM " + table).query(Integer.class).single()).isZero();
            }
        }
    }

    @Test
    void yearUsesEffectiveSettingsAndRespectsCategoryInception() {
        try (var app = start(false, "2028-01")) {
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("""
                    INSERT INTO planning_settings (owner, since, income, target, revision) VALUES
                        ('owner-a', '2027-03', 100000, '2/5', 1),
                        ('owner-a', '2027-07', 100000, '2/5', 2)
                    """).update();
            jdbc.sql("""
                    INSERT INTO planning_category (owner, since, category, name, kind, addition_order, unit, value, plan)
                    VALUES
                        ('owner-a', '2027-03', 'food', 'Продукты', 'essential', 1, 'amount', '30000', 30000),
                        ('owner-a', '2027-07', 'food', 'Продукты', 'essential', 1, 'amount', '35000', 35000),
                        ('owner-a', '2027-07', 'health', 'Здоровье', 'essential', 2, 'amount', '1000', 1000)
                    """).update();
            var store = app.getBean(MonthStore.class);
            YearMonth january = YearMonth.of(2028, 1);
            var previous = store.readYear("owner-a", 2027, january);
            assertThat(previous.categories()).extracting(YearReport.Category::plan)
                    .containsExactly(BigInteger.valueOf(390000), BigInteger.valueOf(6000));
            assertThat(previous.spendingPlan()).isEqualTo(BigInteger.valueOf(396000));
            var rollover = store.readYear("owner-a", 2028, january);
            assertThat(rollover.spendingPlan()).isEqualTo(BigInteger.valueOf(432000));
            assertThat(rollover.totalBuffer()).isZero();
        }
    }

    private static void seedMonth(JdbcClient jdbc, String period, String category, long plan, long actual, int revision) {
        jdbc.sql("INSERT INTO category_month (owner, period, category, plan, actual, revision) VALUES ('owner-a', ?, ?, ?, ?, ?)")
                .params(period, category, plan, actual, revision).update();
    }

    private static void seedFoodRate(JdbcClient jdbc, String period, long amount) {
        jdbc.sql("""
                INSERT INTO planning_category VALUES ('owner-a', ?, 'food', 'Food', 'essential', 1, 'amount', ?, ?)
                """).params(period, Long.toString(amount), amount).update();
    }

    private static void assertLegacyJanuaryRate(MonthStore store, YearMonth january, YearMonth february) {
        assertThat(store.read("owner-a", january).totalPlan()).isEqualTo(BigInteger.valueOf(30000));
        var report = store.readYear("owner-a", january.getYear(), february);
        assertThat(report.spendingPlan()).isEqualTo(BigInteger.valueOf(360000));
        assertThat(report.totalBuffer()).isEqualTo(BigInteger.valueOf(41000));
    }

    private static MockMvc mockMvc(ConfigurableApplicationContext app) {
        return MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app).build();
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void yearSummarySelectsFiguresOnceWhenReportAndRollingWindowOverlap(CapturedOutput output) throws Exception {
        var builder = reportTest("demo")
                .properties("logging.level.org.springframework.jdbc.core.JdbcTemplate=DEBUG");
        try (var app = startReportTest(builder, "2027-03")) {
            int requestStart = output.getAll().length();
            reviewPage(mockMvc(app), "/years/2027");

            String requestLog = output.getAll().substring(requestStart);
            var figuresSelect = Pattern.compile(
                    "Executing prepared SQL statement \\[\\s*SELECT\\b[^\\]]*\\bFROM\\s+month_actuals\\b",
                    Pattern.CASE_INSENSITIVE);
            assertThat(figuresSelect.matcher(requestLog).results().count())
                    .as("figures SELECTs for the Year Summary request")
                    .isEqualTo(1L);
        }
    }

    @Test
    void pastYearEndsInDecemberAndJanuaryUsesThePreviousTwelveMonths() throws Exception {
        try (var app = startReportTest("demo", "2028-01")) {
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app).build();
            mvc.perform(get("/years").param("year", "2027")).andExpect(status().isFound());
            mvc.perform(get("/years/0").principal(() -> "owner-a")).andExpect(status().isBadRequest());
            app.getBean(JdbcClient.class).sql("""
                    INSERT INTO category_month (owner, period, category, plan, actual) VALUES
                        ('owner-a', '2027-04', 'health', 0, 0),
                        ('owner-a', '2027-04', 'travel', 0, 0)
                    """).update();
            Document previous = reviewPage(mvc, "/years/2027");
            assertThat(previous.expectFirst("#average-period").text()).isEqualTo("Январь 2027 — Декабрь 2027");
            assertThat(previous.expectFirst("#year-spending").text()).isEqualTo("131 000 ₽");
            assertThat(previous.select("#average-income .average, #average-spending .average, #average-contributions .average").eachText())
                    .containsExactly("83 333 ₽", "43 667 ₽", "30 000 ₽");
            assertThat(previous.expectFirst("#buffer-cutoff").text()).contains("1 января 2028 года");
            assertThat(previous.expectFirst("#year-buffer").text()).isEqualTo("35 000 ₽");
            assertThat(previous.expectFirst("#row-food .buffer").text()).isEqualTo("16 000 ₽");

            assertThat(previous.expectFirst("#row-health [data-label=Среднее]").text()).isEqualTo("1 000 ₽ 3 из 12 мес.");
            assertThat(previous.expectFirst("#row-travel [data-label=Среднее]").text()).isEqualTo("3 667 ₽ 3 из 12 мес.");

            Document january = reviewPage(mvc, "/years/2028");
            assertThat(january.expectFirst("#average-period").text()).isEqualTo(previous.expectFirst("#average-period").text());
            assertThat(january.expectFirst("#average-spending").text()).isEqualTo("43 667 ₽ 3 из 12 мес.");
            assertThat(january.expectFirst("#row-food .average").text()).isEqualTo("18 000 ₽");
            assertThat(january.expectFirst("#year-buffer").text()).isEqualTo("35 000 ₽");
        }
    }

    @Test
    void historicalAveragesKeepDecemberCutoffAfterJanuary() throws Exception {
        try (var app = startReportTest("demo", "2028-02")) {
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app).build();
            app.getBean(JdbcClient.class).sql("""
                    INSERT INTO month_actuals (owner, period, income, contributions, revision)
                    VALUES ('owner-a', '2028-01', 900000, 90000, 1)
                    """).update();

            Document current = reviewPage(mvc, "/years/2028");
            assertThat(current.expectFirst("#average-period").text()).isEqualTo("Февраль 2027 — Январь 2028");
            assertThat(current.expectFirst("#average-income").text()).isEqualTo("350 667 ₽ 3 из 12 мес.");

            Document previous = reviewPage(mvc, "/years/2027");
            assertThat(previous.expectFirst("#average-period").text()).isEqualTo("Январь 2027 — Декабрь 2027");
            assertThat(previous.expectFirst("#average-income").text()).isEqualTo("83 333 ₽ 3 из 12 мес.");
            assertThat(previous.expectFirst("#average-contributions").text()).isEqualTo("30 000 ₽ 3 из 12 мес.");
        }
    }

    @Test
    void staleMonthTabKeepsItsDraftAfterAnotherTabRecordsZero() throws Exception {
        try (var app = startReportTest("fixture", "2027-03")) {
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app).build();
            var first = reviewPage(mvc, EDIT).expectFirst("#month-form");
            var second = reviewPage(mvc, EDIT).expectFirst("#month-form");
            assertThat(second.expectFirst("#income").val()).isEmpty();
            cashPost(mvc, first, Map.of("income", "0")).andExpect(status().isFound());

            var response = cashPost(mvc, second, Map.of("contributions", "123"))
                    .andExpect(status().isConflict()).andReturn().getResponse();
            var conflict = Jsoup.parse(response.getContentAsString(StandardCharsets.UTF_8));
            assertThat(conflict.expectFirst("#income").val()).isEmpty();
            assertThat(conflict.expectFirst("#contributions").val()).isEqualTo("123");
            assertThat(revision(conflict)).isNotEqualTo(second.expectFirst("input[name=revision]").val())
                    .isEqualTo(revision(reviewPage(mvc, EDIT)));
        }
    }

    @Test
    void historyAndReportUseTheMoscowMonthAtRollover() throws Exception {
        // At 21:30 UTC on November 30, Moscow has already reached December 1.
        var rollover = reportTest("fixture").initializers(context -> {
            var web = (GenericWebApplicationContext) context;
            web.registerBean("rolloverPeriod", BudgetPeriod.class, () -> new BudgetPeriod("2026-11") {
                @Override
                YearMonth currentInMoscow() {
                    return YearMonth.from(todayInMoscow());
                }

                @Override
                LocalDate todayInMoscow() {
                    return LocalDate.of(2026, 12, 1);
                }
            }, definition -> definition.setPrimary(true));
        });
        try (var app = startReportTest(rollover, "2026-11")) {
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app).build();
            var selection = mvc.perform(get("/history").principal(() -> "owner-a"))
                    .andExpect(status().isFound()).andReturn().getResponse();
            assertThat(selection.getRedirectedUrl()).isEqualTo("/history/2026-11");
            var form = reviewPage(mvc, "/history/2026-11").expectFirst("#history-form");
            cashPost(mvc, form, Map.of("income", "30000")).andExpect(status().isFound());
            var report = reviewPage(mvc, "/years/2026");
            assertThat(report.expectFirst("#average-period").text()).isEqualTo("Декабрь 2025 — Ноябрь 2026");
            assertThat(report.expectFirst("#average-income").text()).isEqualTo("30 000 ₽ 1 из 12 мес.");
            mvc.perform(get("/history/2026-12").principal(() -> "owner-a")).andExpect(status().isBadRequest());
        }
    }

    @Test
    void legacyDemoKeepsUnprovenZeroesMissingUntilConfirmedInHistory() throws Exception {
        var source = new DriverManagerDataSource(reportDatabaseUrl());
        var schema = new ClassPathResource("sql/init/schema.sql").getContentAsString(StandardCharsets.UTF_8);
        // The original catalogue and actuals tables precede the recording table.
        var legacySchema = schema.substring(0, schema.indexOf("CREATE TABLE IF NOT EXISTS month_figure_recording"));
        new ResourceDatabasePopulator(new ByteArrayResource(legacySchema.getBytes(StandardCharsets.UTF_8)))
                .execute(source);
        var jdbc = JdbcClient.create(source);
        jdbc.sql("""
                INSERT INTO month_actuals (owner, period, income, contributions, revision) VALUES
                    ('owner-a', '2027-02', 0, 0, 1),
                    ('owner-a', '2027-03', 0, 0, 2)
                """).update();
        jdbc.sql("""
                WITH RECURSIVE months(n) AS (VALUES (1) UNION ALL SELECT n + 1 FROM months WHERE n < 11)
                INSERT INTO category_month (owner, period, category, plan, actual)
                SELECT 'owner-a', printf('2026-%02d', n), 'food', 24000, 24000 FROM months
                UNION ALL
                SELECT 'owner-a', printf('2026-%02d', n), 'housing', 12000, 12000 FROM months
                """).update();
        jdbc.sql("""
                INSERT INTO category_month (owner, period, category, plan, actual) VALUES
                    ('owner-a', '2026-11', 'travel', 8000, 0),
                    ('owner-a', '2026-12', 'food', 22000, 25000),
                    ('owner-a', '2026-12', 'housing', 12000, 24000),
                    ('owner-a', '2027-01', 'housing', 13000, 12000),
                    ('owner-a', '2027-01', 'food', 24000, 25000),
                    ('owner-a', '2027-01', 'health', 3000, 1000),
                    ('owner-a', '2027-01', 'leisure', 12000, 10000),
                    ('owner-a', '2027-01', 'travel', 8000, 5000),
                    ('owner-a', '2027-02', 'housing', 13000, 13000),
                    ('owner-a', '2027-02', 'food', 24000, 23000),
                    ('owner-a', '2027-02', 'health', 3000, 2000),
                    ('owner-a', '2027-02', 'leisure', 12000, 14000),
                    ('owner-a', '2027-02', 'travel', 8000, 6000),
                    ('owner-a', '2027-03', 'housing', 13000, 13000),
                    ('owner-a', '2027-03', 'food', 24000, 6000),
                    ('owner-a', '2027-03', 'health', 3000, 0),
                    ('owner-a', '2027-03', 'leisure', 12000, 1000),
                    ('owner-a', '2027-03', 'travel', 8000, 0),
                    ('owner-b', '2026-12', 'food', 22000, 24000),
                    ('owner-b', '2026-12', 'housing', 12000, 24000),
                    ('owner-b', '2027-03', 'health', 3000, 0),
                    ('owner-b', '2027-03', 'travel', 8000, 0)
                """).update();
        try (var app = startReportTest("demo", "2027-04")) {
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app).build();
            var report = reviewPage(mvc, "/years/2027");
            assertThat(report.select("#average-income, #average-contributions").eachText())
                    .containsExactly("Нет данных 0 из 12 мес.", "Нет данных 0 из 12 мес.");
            assertThat(report.expectFirst("#row-health [data-label=Среднее]").text()).isEqualTo("1 500 ₽ 2 из 12 мес.");
            assertThat(report.expectFirst("#row-travel [data-label=Среднее]").text()).isEqualTo("5 500 ₽ 2 из 12 мес.");
            var form = reviewPage(mvc, "/history/2027-03").expectFirst("#history-form");
            assertThat(form.expectFirst("#income").val()).isEmpty();
            assertThat(form.expectFirst("#contributions").val()).isEmpty();
            assertThat(form.expectFirst("#amount-health").val()).isEmpty();
            assertThat(form.expectFirst("#amount-travel").val()).isEmpty();
            cashPost(mvc, form, Map.of("income", "0", "contributions", "0", "amount-health", "0", "amount-travel", "0"))
                    .andExpect(status().isFound());
        }
        try (var app = startReportTest("demo", "2027-04")) {
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app).build();
            var report = reviewPage(mvc, "/years/2027");
            assertThat(report.select("#average-income, #average-contributions").eachText())
                    .containsExactly("0 ₽ 1 из 12 мес.", "0 ₽ 1 из 12 мес.");
            assertThat(report.expectFirst("#row-health [data-label=Среднее]").text()).isEqualTo("1 000 ₽ 3 из 12 мес.");
            assertThat(report.expectFirst("#row-travel [data-label=Среднее]").text()).isEqualTo("3 667 ₽ 3 из 12 мес.");
            var unseededReport = Jsoup.parse(mvc.perform(get("/years/2027").principal(() -> "owner-b"))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(unseededReport.expectFirst("#row-health [data-label=Среднее]").text())
                    .isEqualTo("Нет данных 0 из 12 мес.");
            assertThat(unseededReport.expectFirst("#row-travel [data-label=Среднее]").text())
                    .isEqualTo("Нет данных 0 из 12 мес.");
        }
    }

    @Test
    void freshDemoIncludesBothRecordedMarchZeroes() throws Exception {
        try (var app = startReportTest("demo", "2027-04")) {
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app).build();
            var report = reviewPage(mvc, "/years/2027");
            assertThat(report.select("#average-income, #average-contributions").eachText())
                    .containsExactly("83 333 ₽ 3 из 12 мес.", "30 000 ₽ 3 из 12 мес.");
            assertThat(report.expectFirst("#row-health [data-label=Среднее]").text()).isEqualTo("1 000 ₽ 3 из 12 мес.");
            assertThat(report.expectFirst("#row-travel [data-label=Среднее]").text()).isEqualTo("3 667 ₽ 3 из 12 мес.");
        }
    }

    @Test
    void rollingPeriodLinksExactlyTheMonthsWithRecordedActuals() throws Exception {
        try (var app = startReportTest("fixture", "2026-11")) {
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app).build();
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("""
                    INSERT INTO month_actuals (owner, period, income, contributions, revision) VALUES
                        ('owner-a', '2025-12', 30000, 0, 1),
                        ('owner-a', '2026-02', 0, 5000, 1)
                    """).update();
            seedMonth(jdbc, "2026-03", "food", 0, 4000, 1);

            Document report = reviewPage(mvc, "/years/2026");
            assertThat(report.expectFirst("#average-period").text()).isEqualTo("Ноябрь 2025 — Октябрь 2026");
            assertThat(report.select("#average-months a").eachAttr("href"))
                    .containsExactly("/months/2025-12", "/months/2026-02", "/months/2026-03");
        }
    }

    @Test
    void rollingAveragesIncludeRecordedZeroesAndExcludeGapsAndLegacyDefaults() throws Exception {
        try (var app = startReportTest("fixture", "2026-11")) {
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app).build();
            var jdbc = app.getBean(JdbcClient.class);
            jdbc.sql("""
                    INSERT INTO month_actuals (owner, period, income, contributions, revision) VALUES
                        ('owner-a', '2025-10', 90000, 9000, 1),
                        ('owner-a', '2025-11', 30000, 3000, 1),
                        ('owner-a', '2026-02', 0, 0, 1),
                        ('owner-a', '2026-05', 50000, 5000, 1),
                        ('owner-a', '2026-06', 0, 0, 2),
                        ('owner-a', '2026-10', 40000, 4000, 1),
                        ('owner-a', '2026-11', 90000, 9000, 1),
                        ('owner-b', '2026-08', 90000, 9000, 1)
                    """).update();
            jdbc.sql("""
                    INSERT INTO category_month (owner, period, category, plan, actual, revision) VALUES
                        ('owner-a', '2025-11', 'food', 0, 30000, 0),
                        ('owner-a', '2026-02', 'food', 0, 0, 0),
                        ('owner-a', '2026-05', 'food', 0, 50000, 1),
                        ('owner-a', '2026-06', 'food', 10000, 0, 0),
                        ('owner-a', '2026-06', 'travel', 10000, 0, 0),
                        ('owner-a', '2026-07', 'food', 9000, 0, 0),
                        ('owner-a', '2026-10', 'food', 0, 40000, 1),
                        ('owner-a', '2026-10', 'health', 0, 0, 1),
                        ('owner-a', '2026-11', 'food', 0, 90000, 1)
                    """).update();

            Document history = reviewPage(mvc, "/history/2026-02");
            assertThat(history.expectFirst("#amount-food").val()).isEmpty();
            mvc.perform(post("/history/2026-02").principal(() -> "owner-a")
                    .param("revision", revision(history))
                    .param("planRevision", history.expectFirst("input[name=planRevision]").val())
                    .param("income", "0").param("contributions", "0")
                    .param("plan-food", "0").param("amount-food", "0"))
                    .andExpect(status().isFound());

            Document report = reviewPage(mvc, "/years/2026");
            assertThat(report.expectFirst("#average-period").text()).isEqualTo("Ноябрь 2025 — Октябрь 2026");
            assertThat(report.expectFirst("#average-income").text()).isEqualTo("30 000 ₽ 4 из 12 мес.");
            assertThat(report.expectFirst("#average-spending").text()).isEqualTo("30 000 ₽ 4 из 12 мес.");
            assertThat(report.expectFirst("#average-contributions").text()).isEqualTo("3 000 ₽ 4 из 12 мес.");
            assertThat(report.expectFirst("#row-food [data-label=Среднее]").text()).isEqualTo("30 000 ₽ 4 из 12 мес.");
            assertThat(report.expectFirst("#row-health [data-label=Среднее]").text()).isEqualTo("0 ₽ 1 из 12 мес.");

            assertThat(report.expectFirst("#row-travel [data-label=Среднее]").text()).isEqualTo("Нет данных 0 из 12 мес.");

            Document month = reviewPage(mvc, "/months/2026-06?edit=true");
            assertThat(month.expectFirst("#amount-travel").val()).isEmpty();
            var fields = monthFields(month);
            assertThat(fields).containsEntry("income", "").containsEntry("contributions", "");
            fields.put("amount-travel", "0");
            var request = post("/months/2026-06").principal(() -> "owner-a");
            fields.forEach(request::param);
            mvc.perform(request).andExpect(status().isFound());
            Document updated = reviewPage(mvc, "/years/2026");
            assertThat(updated.expectFirst("#row-travel [data-label=Среднее]").text()).isEqualTo("0 ₽ 1 из 12 мес.");
            assertThat(updated.expectFirst("#row-food [data-label=Среднее]").text()).isEqualTo("30 000 ₽ 4 из 12 мес.");
            assertThat(updated.expectFirst("#average-spending").text()).isEqualTo("24 000 ₽ 5 из 12 мес.");

            assertThat(updated.expectFirst("#average-income").text()).isEqualTo("30 000 ₽ 4 из 12 мес.");
            assertThat(updated.expectFirst("#average-contributions").text()).isEqualTo("3 000 ₽ 4 из 12 мес.");

            Document planOnly = reviewPage(mvc, "/history/2026-07");
            assertThat(planOnly.expectFirst("#income").val()).isEmpty();
            assertThat(planOnly.expectFirst("#contributions").val()).isEmpty();
            mvc.perform(post("/history/2026-07").principal(() -> "owner-a")
                    .param("revision", revision(planOnly))
                    .param("planRevision", planOnly.expectFirst("input[name=planRevision]").val())
                    .param("income", "").param("contributions", "").param("plan-food", "10000"))
                    .andExpect(status().isFound());
            assertThat(reviewPage(mvc, "/history/2026-07").expectFirst("#plan-food").val()).isEqualTo("10 000");
            assertThat(reviewPage(mvc, "/investments/2026-07").expectFirst("#budget-contributions").text())
                    .isEqualTo("Нет записи в бюджете");
            updated = reviewPage(mvc, "/years/2026");
            assertThat(updated.expectFirst("#average-income").text()).isEqualTo("30 000 ₽ 4 из 12 мес.");
            assertThat(updated.expectFirst("#average-contributions").text()).isEqualTo("3 000 ₽ 4 из 12 мес.");
            assertThat(updated.expectFirst("#average-spending").text()).isEqualTo("24 000 ₽ 5 из 12 мес.");

            month = reviewPage(mvc, "/months/2026-06?edit=true");
            fields = monthFields(month);
            fields.put("income", "0");
            var zeroIncome = post("/months/2026-06").principal(() -> "owner-a");
            fields.forEach(zeroIncome::param);
            mvc.perform(zeroIncome).andExpect(status().isFound());
            updated = reviewPage(mvc, "/years/2026");
            assertThat(updated.expectFirst("#average-income").text()).isEqualTo("24 000 ₽ 5 из 12 мес.");
            assertThat(updated.expectFirst("#average-contributions").text()).isEqualTo("3 000 ₽ 4 из 12 мес.");

            planOnly = reviewPage(mvc, "/history/2026-07");
            mvc.perform(post("/history/2026-07").principal(() -> "owner-a")
                    .param("revision", revision(planOnly))
                    .param("planRevision", planOnly.expectFirst("input[name=planRevision]").val())
                    .param("income", "").param("contributions", "0").param("plan-food", "10000"))
                    .andExpect(status().isFound());
            assertThat(reviewPage(mvc, "/investments/2026-07").expectFirst("#budget-contributions").text())
                    .isEqualTo("0 ₽");
            updated = reviewPage(mvc, "/years/2026");
            assertThat(updated.expectFirst("#average-income").text()).isEqualTo("24 000 ₽ 5 из 12 мес.");
            assertThat(updated.expectFirst("#average-contributions").text()).isEqualTo("2 400 ₽ 5 из 12 мес.");

            Document empty = reviewPage(mvc, "/years/2024");
            assertThat(empty.expectFirst("#average-period").text()).isEqualTo("Январь 2024 — Декабрь 2024");
            assertThat(empty.select("#average-income, #average-spending, #average-contributions").eachText())
                    .containsExactly("Нет данных 0 из 12 мес.", "Нет данных 0 из 12 мес.", "Нет данных 0 из 12 мес.");
        }
    }

    @Test
    void editingSelectedPeriodsChangesOnlyTheirActualsAndLaterOpeningBuffers() throws Exception {
        try (var app = start()) {
            var owner = signedIn(app, "owner-a");
            assertThat(owner.get("/months?year=2027&month=1").status()).isEqualTo(302);
            String january = "/months/2027-01";
            String february = "/months/2027-02";
            Document form = owner.get(january + "?edit=true").html();
            assertThat(form.expectFirst("h1").text()).isEqualTo("Январь 2027");
            assertThat(form.expectFirst("#actual-income").text()).isEqualTo("98 000 ₽");
            assertThat(owner.get(february).html().expectFirst("#row-food .buffer").text()).isEqualTo("−3 000 ₽");
            assertThat(owner.save(form, Map.of("amount-food", "28 000", "income", "87 000")).status()).isEqualTo(302);
            var januarySaved = owner.get(january).html();
            assertThat(januarySaved.expectFirst("#row-food .buffer").text()).isEqualTo("−2 000 ₽");
            assertThat(januarySaved.expectFirst("#row-food .remainder").text()).isEqualTo("−4 000 ₽");
            var februarySaved = owner.get(february).html();
            assertThat(februarySaved.expectFirst("#row-food .buffer").text()).isEqualTo("−6 000 ₽");
            assertThat(februarySaved.expectFirst("#row-food .plan").text()).isEqualTo("24 000 ₽");
            assertThat(februarySaved.expectFirst("#actual-income").text()).isEqualTo("102 000 ₽");

            String availableLabel = "Доступно с учётом буфера";
            assertThat(februarySaved.select("thead th").eachText()).contains(availableLabel);
            var travel = februarySaved.expectFirst("#row-travel");
            assertThat(travel.expectFirst(".plan").text()).isEqualTo("8 000 ₽");
            assertThat(travel.expectFirst(".actual").text()).isEqualTo("6 000 ₽");
            assertThat(travel.expectFirst(".remainder").text()).isEqualTo("2 000 ₽");
            assertThat(travel.expectFirst(".buffer").text()).isEqualTo("3 000 ₽");
            assertThat(travel.expectFirst(".available").attr("data-label")).isEqualTo(availableLabel);
            assertThat(travel.expectFirst(".available").text()).isEqualTo("5 000 ₽");

            var nextYear = owner.get("/months/2028-01?edit=true").html();
            assertThat(nextYear.expectFirst("#actual-income").text()).isEqualTo("0 ₽");
            assertThat(owner.save(nextYear, Map.of("contributions", "7", "amount-travel", "501")).status()).isEqualTo(302);
            var reopened = owner.get("/months/2028-01").html();
            assertThat(reopened.expectFirst("#row-travel .actual").text()).isEqualTo("501 ₽");
            assertThat(reopened.expectFirst("#actual-contributions").text()).isEqualTo("7 ₽");
        }
    }

    @Test
    void changedPlanningIncomeRequiresReviewBeforeSavingAPercentage() throws Exception {
        try (var app = start()) {
            var owner = signedIn(app, "owner-a");
            Document oldForm = owner.get(EDIT).html();
            Document settings = owner.get("/settings").html();
            var plan = settingsDraft(settings);
            assertThat(owner.plan(settings, new PlanDraft("120000", plan.targetUnit(), plan.targetValue(), plan.rows()))
                    .status()).isEqualTo(204);
            Page conflict = owner.save(oldForm, Map.of("unit-food", "percent", "percent-food", "25"));
            assertThat(conflict.status()).isEqualTo(409);
            assertThat(conflict.html().expectFirst("#percent-food").val()).isEqualTo("25");
            assertThat(conflict.html().expectFirst("#amount-food").val()).isEqualTo("30 000");
            assertThat(owner.get(MARCH).html().expectFirst("#row-food .actual").text()).isEqualTo("6 000 ₽");
            assertThat(owner.save(conflict.html(), Map.of()).status()).isEqualTo(302);
            assertThat(owner.get(MARCH).html().expectFirst("#row-food .actual").text()).isEqualTo("30 000 ₽");
        }
    }

    @Test
    void fractionalDraftStaysEditableAndCannotBypassAConflictingSave() throws Exception {
        try (var app = start()) {
            var desktop = signedIn(app, "owner-a");
            var phone = signedIn(app, "owner-a");
            Document oldForm = phone.get(EDIT).html();
            var incomplete = monthFields(oldForm);
            incomplete.remove("amount-food");
            Page missing = phone.post(MARCH, incomplete);
            assertThat(missing.status()).isEqualTo(422);
            assertThat(missing.html().expectFirst("#error-amount-food").text()).contains("целых рублях");
            assertThat(missing.html().expectFirst("#amount-food").val()).isEmpty();
            assertMonth(missing.html(), "6 000", "20 000", "18 000");

            Page invalid = phone.save(oldForm, "1 234,50");
            assertThat(invalid.status()).isEqualTo(422);
            assertThat(invalid.html().expectFirst("#amount-food").val()).isEqualTo("1 234,50");
            assertThat(invalid.html().expectFirst("#error-amount-food").text()).contains("целых рублях");
            assertMonth(desktop.get(MARCH).html(), "6 000", "20 000", "18 000");

            assertThat(desktop.save(desktop.get(EDIT).html(), "25 000").status()).isEqualTo(302);
            Page stillInvalid = phone.save(invalid.html(), "1 234,50");
            assertThat(revision(stillInvalid.html())).isEqualTo(revision(oldForm));
            Page conflict = phone.save(stillInvalid.html(), "28 177");
            assertThat(conflict.status()).isEqualTo(409);
            assertThat(conflict.html().expectFirst("#save-conflict").text()).contains("Месяц уже изменён");
            assertMonth(conflict.html(), "25 000", "39 000", "−1 000");
            assertThat(conflict.html().expectFirst("#amount-food").val()).isEqualTo("28 177");
            assertThat(conflict.html().select("#save-success")).isEmpty();
            assertMonth(desktop.get(MARCH).html(), "25 000", "39 000", "−1 000");

            assertThat(phone.save(conflict.html(), "28 177").status()).isEqualTo(302);
            assertMonth(desktop.get(MARCH).html(), "28 177", "42 177", "−4 177");
        }
    }

    @Test
    void guestsExploreOnlyTheReadOnlySyntheticDemo() throws Exception {
        String password = "synthetic-pilot-password";
        try (var app = new SpringApplicationBuilder(FinanceLabApplication.class)
                .contextFactory(webType -> new GenericWebApplicationContext(new MockServletContext()))
                .run("--budget.current-month=2027-03",
                        "--spring.datasource.url=jdbc:sqlite:" + directory.resolve("guest-test.sqlite"),
                        "--budget.pilot-password-hash=" + new BCryptPasswordEncoder().encode(password),
                        "--spring.main.banner-mode=off", "--logging.level.root=WARN")) {
            app.getBean(InvestmentStore.class).addAccount(PilotIdentity.ID, "Private pilot account");
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app)
                    .addFilters(app.getBean("springSecurityFilterChain", jakarta.servlet.Filter.class)).build();
            var landing = mvc.perform(get("/")).andExpect(status().isOk()).andReturn();
            assertThat(Jsoup.parse(landing.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .select("main a").eachAttr("href")).containsExactly("/demo", "/login");

            var result = mvc.perform(get("/demo").param("owner", "pilot-owner").param("edit", "true"))
                    .andExpect(status().isOk()).andReturn();
            Document demo = Jsoup.parse(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(demo.select("main nav a").eachAttr("href")).containsExactly("#budget", "#investments-demo", "#fire");
            assertThat(demo.select("#budget td").text().replace('\u00a0', ' ')).contains("16 500 ₽");
            assertThat(demo.select("#investments-demo th[scope=row]").eachText())
                    .containsExactly("Брокерский счёт", "Вклад");
            assertThat(demo.select("#fire dd").eachText()).contains("20%");
            assertThat(demo.select("main form, main input")).isEmpty();
            assertThat(demo.select("form").eachAttr("action")).containsExactly("/language");
            assertThat(demo.text()).doesNotContain("Private pilot account");

            assertThat(switchLanguage(mvc, result, "en").getHeader("Location")).isEqualTo("/demo");
            var english = new Cookie("budget-language", "en");
            Document englishLanding = page(mvc.perform(get("/").cookie(english)).andExpect(status().isOk()).andReturn());
            assertThat(englishLanding.expectFirst("a[href=/demo]").text()).isEqualTo("Open demo");
            Document englishDemo = page(mvc.perform(get("/demo").cookie(english)).andExpect(status().isOk()).andReturn());
            assertThat(englishDemo.expectFirst("html").attr("lang")).isEqualTo("en");
            assertThat(englishDemo.expectFirst("h1").text()).isEqualTo("Finance Lab demo");
            assertThat(englishDemo.select("#investments-demo th[scope=row]").eachText()).containsExactly("Brokerage account", "Deposit");
            assertThat(englishDemo.select("#budget td").eachText()).isEqualTo(demo.select("#budget td").eachText());

            for (String path : List.of(MARCH, "/investments/2027-03", "/fire", "/settings", "/history", "/years/2027")) {
                mvc.perform(get(path)).andExpect(status().isFound())
                    .andExpect(r -> assertThat(java.net.URI.create(r.getResponse().getRedirectedUrl()).getPath()).isEqualTo("/login"));
            }
            var login = mvc.perform(get("/login")).andExpect(status().isOk()).andReturn();
            var session = (MockHttpSession) login.getRequest().getSession(false);
            String token = csrf(Jsoup.parse(login.getResponse().getContentAsString(StandardCharsets.UTF_8)));
            mvc.perform(post("/investments/2027-03/accounts").session(session)
                    .param("_csrf", token).param("name", "Guest write")).andExpect(status().isFound())
                    .andExpect(r -> assertThat(java.net.URI.create(r.getResponse().getRedirectedUrl()).getPath()).isEqualTo("/login"));
            mvc.perform(post("/demo").session(session).param("_csrf", token)).andExpect(status().isFound())
                    .andExpect(r -> assertThat(java.net.URI.create(r.getResponse().getRedirectedUrl()).getPath()).isEqualTo("/login"));

            var signedIn = mvc.perform(post("/login").session(session).param("_csrf", token)
                            .param("username", "pilot-owner").param("password", password))
                    .andExpect(status().isFound()).andReturn();
            var ownerSession = (MockHttpSession) signedIn.getRequest().getSession(false);
            mvc.perform(get("/").session(ownerSession)).andExpect(status().isFound());
            var owner = mvc.perform(get("/investments/2027-03").session(ownerSession))
                    .andExpect(status().isOk()).andReturn();
            Document investments = Jsoup.parse(owner.getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(investments.text()).contains("Private pilot account").doesNotContain("Guest write", "Брокерский счёт");
            mvc.perform(post("/demo").session(ownerSession).param("_csrf", csrf(investments)))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    void directMonthRequestsUseOnlyTheAuthenticatedOwner() throws Exception {
        try (var app = start()) {
            var guest = new Browser(app);
            assertThat(guest.get(MARCH).status()).isEqualTo(302);
            assertThat(guest.post(MARCH, Map.of("amount-food", "42", "revision", "0")).status()).isEqualTo(403);
            var first = signedIn(app, "owner-a");
            var second = signedIn(app, "owner-b");
            assertThat(first.save(first.get(EDIT).html(), "25 000").status()).isEqualTo(302);
            Document direct = second.get(EDIT + "&owner=owner-a").html();
            assertMonth(direct, "6 000", "20 000", "18 000");
            assertThat(second.save(direct, Map.of("owner", "owner-a", "amount-food", "7 500,00")).status()).isEqualTo(302);
            assertMonth(second.get(MARCH).html(), "7 500", "21 500", "16 500");
            assertMonth(first.get(MARCH).html(), "25 000", "39 000", "−1 000");
            assertThat(second.get("/owners/owner-a" + MARCH).status()).isEqualTo(404);
        }
    }

    @Test
    void settingsChangeOnlyThisOwnerFromMarchOnwardAndRejectInvalidOrStaleReplacements() throws Exception {
        try (var app = start()) {
            var desktop = signedIn(app, "owner-a");
            var phone = signedIn(app, "owner-a");
            var other = signedIn(app, "owner-b");
            Document form = desktop.get("/settings").html();
            Document phoneForm = phone.get("/settings").html();
            PlanDraft draft = settingsDraft(form);
            assertThat(draft.rows()).extracting(PlanDraft.Row::name)
                    .containsExactly("Жильё", "Продукты", "Здоровье", "Развлечения", "Путешествия");
            var invalid = new ArrayList<>(draft.rows());
            invalid.set(4, invalid.get(4).withValue("poolPercent", "50"));
            Page rejected = desktop.plan(form, new PlanDraft("100000", "incomePercent", "40", invalid));
            assertThat(rejected.status()).isEqualTo(422);
            assertThat(rejected.html().text()).contains("110 %", "10 %");
            assertThat(desktop.plan(form, new PlanDraft("1 234,50", "incomePercent", "40", draft.rows())).status())
                    .isEqualTo(422);
            assertAllocations(phone.get(MARCH).html(), "40 000", "20 000");
            PlanDraft raised = new PlanDraft("120000", draft.targetUnit(), draft.targetValue(), draft.rows());
            assertThat(desktop.plan(form, raised).status()).isEqualTo(204);
            assertThat(phone.plan(phoneForm, draft).status()).isEqualTo(409);
            for (String past : List.of("2027-01", "2027-02")) {
                Document month = phone.get("/months/" + past).html();
                assertAllocations(month, "40 000", "20 000");
                assertThat(month.expectFirst("#row-leisure .plan").wholeText()).isEqualTo("12 000 ₽");
            }
            for (String period : List.of("2027-03", "2027-04", "2028-01")) {
                Document month = phone.get("/months/" + period).html();
                assertAllocations(month, "48 000", "32 000");
                assertThat(month.expectFirst("#row-leisure .plan").wholeText()).isEqualTo("19 200 ₽");
                assertThat(month.expectFirst("#row-food .buffer").wholeText()).isEqualTo("−2 000 ₽");
            }
            assertMonth(phone.get(MARCH).html(), "6 000", "20 000", "18 000");
            assertAllocations(other.get(MARCH).html(), "40 000", "20 000");
            Document report = phone.get("/years/2027").html();
            assertThat(report.expectFirst("#year-planned-spending").text()).isEqualTo("840 000 ₽");
            assertThat(report.expectFirst("#year-planned-investments").text()).isEqualTo("560 000 ₽");
            Document otherReport = other.get("/years/2027").html();
            assertThat(otherReport.expectFirst("#year-planned-spending").text()).isEqualTo("720 000 ₽");
            assertThat(otherReport.expectFirst("#year-planned-investments").text()).isEqualTo("480 000 ₽");
        }
    }

    @Test
    void monthlyInvestmentPlanShowsTargetOnlyWhenFundingFallsShort() throws Exception {
        try (var app = new SpringApplicationBuilder(FinanceLabApplication.class).profiles("demo")
                .contextFactory(webType -> new GenericWebApplicationContext(new MockServletContext()))
                .run("--budget.current-month=2027-03",
                        "--spring.datasource.url=jdbc:sqlite:" + directory.resolve("budget.sqlite"),
                        "--budget.owner-a-password=fixture-owner-a", "--budget.owner-b-password=fixture-owner-b",
                        "--spring.main.banner-mode=off", "--logging.level.root=WARN")) {
            var mvc = MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) app).build();
            Document funded = reviewPage(mvc, MARCH);
            assertThat(funded.select("#plan-target, #investment-shortfall")).isEmpty();
            String investmentPlan = "dl[aria-labelledby=investment-plan-heading]";
            assertThat(funded.select(investmentPlan + " > div > dd").eachText()).containsExactly("40 000 ₽");
            assertThat(funded.select("#summary-heading + dl #actual-contributions").eachText())
                    .containsExactly("10 000 ₽");
            assertThat(funded.select("dl[aria-describedby=investment-shortfall]")).isEmpty();

            Document settings = Jsoup.parse(mvc.perform(get("/settings").principal(() -> "owner-a")
                            .requestAttr("_csrf", new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", "fixture")))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
            var form = settings.expectFirst("#plan-form");
            var draft = new PlanDraft("65000", "amount", "40000", settingsDraft(settings).rows());
            var save = new SettingsController.Save(form.attr("data-period"), Long.parseLong(form.attr("data-revision")), draft);
            mvc.perform(post("/settings").principal(() -> "owner-a")
                            .contentType("application/json").content(JSON.writeValueAsString(save)))
                    .andExpect(status().isNoContent());

            Document shortfall = reviewPage(mvc, MARCH);
            assertThat(shortfall.expectFirst("#investment-shortfall").text())
                    .isEqualTo("После необходимых расходов до инвестиционной цели не хватает 15 000 ₽.");
            assertThat(shortfall.select(investmentPlan + "[aria-describedby=investment-shortfall] > div > dd").eachText())
                    .containsExactly("40 000 ₽", "25 000 ₽");
            assertThat(shortfall.select("#summary-heading + dl #actual-contributions").eachText())
                    .containsExactly("10 000 ₽");
            assertThat(shortfall.select("#plan-shortfall")).isEmpty();
            var english = new Cookie("budget-language", "en");
            Document englishMonth = page(mvc.perform(get(MARCH).principal(() -> "owner-a").cookie(english))
                    .andExpect(status().isOk()).andReturn());
            assertThat(englishMonth.expectFirst("#investment-shortfall").text())
                    .isEqualTo("After essential expenses, the investment target is short by 15 000 ₽.");
            var negative = new PlanDraft("65000", "amount", "40000", List.of(
                    new PlanDraft.Row("", "Essential", "essential", "annual", "-1200")));
            mvc.perform(post("/settings/preview").principal(() -> "owner-a").cookie(english)
                            .contentType("application/json").content(JSON.writeValueAsString(negative)))
                    .andExpect(status().is(422))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.error")
                            .value("The planned amount cannot be negative."));

        }
    }

    @Test
    void emptyOwnerCanSetUpRenameRegroupAndReopenWithoutHistory() throws Exception {
        String first;
        String second;
        try (var app = start(false)) {
            var owner = signedIn(app, "owner-a");
            Document empty = owner.get(MARCH).html();
            assertThat(empty.text()).contains("План пока не задан");
            assertThat(empty.expectFirst("#spending").wholeText()).isEqualTo("0 ₽");
            Document form = owner.get("/settings").html();
            assertThat(settingsDraft(form).rows()).isEmpty();
            var a = new PlanDraft.Row("", "А", "discretionary", "poolPercent", "50");
            var b = new PlanDraft.Row("", "Б", "discretionary", "poolPercent", "50");
            assertThat(owner.plan(form, new PlanDraft("7", "incomePercent", "0", List.of(a, b))).status()).isEqualTo(204);
            form = owner.get("/settings").html();
            var entries = settingsDraft(form).rows();
            first = entries.get(0).code();
            second = entries.get(1).code();
            assertThat(first).isNotBlank().isNotEqualTo(second);
            assertThat(owner.plan(form, new PlanDraft("7", "incomePercent", "0", List.of(
                    new PlanDraft.Row(first, "Я", "discretionary", "fraction", "1/2"), entries.get(1)))).status())
                    .isEqualTo(204);
        }
        try (var app = start(false)) {
            var owner = signedIn(app, "owner-a");
            Document month = owner.get(MARCH).html();
            assertThat(month.select(".category-name").eachText()).containsExactly("Я", "Б");
            assertThat(month.select(".plan").eachText()).containsExactly("4 ₽", "3 ₽");
            assertThat(month.select(".buffer, .actual").eachText()).containsOnly("0 ₽");
            Document form = owner.get("/settings").html();
            assertThat(settingsDraft(form).rows()).extracting(PlanDraft.Row::code).containsExactly(first, second);
            var regrouped = new PlanDraft("101", "incomePercent", "50", List.of(
                    new PlanDraft.Row(first, "Я", "essential", "annual", "366"),
                    new PlanDraft.Row(second, "Б", "discretionary", "poolPercent", "60"),
                    new PlanDraft.Row("", "В", "discretionary", "poolPercent", "40")));
            var other = signedIn(app, "owner-b");
            assertThat(other.plan(other.get("/settings").html(), regrouped).status()).isEqualTo(422);
            assertThat(owner.plan(form, regrouped).status()).isEqualTo(204);
            month = owner.get(MARCH).html();
            assertThat(month.select(".plan").eachText()).containsExactly("31 ₽", "11 ₽", "8 ₽");
            assertAllocations(month, "51", "19");
            assertThat(owner.save(owner.get(EDIT).html(), Map.of("amount-" + first, "9")).status()).isEqualTo(302);
            assertThat(owner.get(MARCH).html().select(".actual").eachText()).containsExactly("9 ₽", "0 ₽", "0 ₽");
            assertThat(owner.get("/months/2027-02").html().select("tbody tr")).isEmpty();
            assertThat(other.get(MARCH).html().select("tbody tr")).isEmpty();
        }
        try (var demo = start()) {
            var existingOwner = signedIn(demo, "owner-a");
            assertThat(existingOwner.get("/months/2027-02").html().select("tbody tr")).isEmpty();
            assertThat(existingOwner.get(MARCH).html().select(".actual").eachText()).containsExactly("9 ₽", "0 ₽", "0 ₽");
            assertMonth(signedIn(demo, "owner-b").get(MARCH).html(), "6 000", "20 000", "18 000");
        }
    }

    @Test
    void correctingPreviousYearRecalculatesCurrentAndFuturePlansAndKeepsPastSnapshots() throws Exception {
        String december = "/history/2026-12";
        try (var app = start()) {
            var owner = signedIn(app, "owner-a");
            assertThat(navigationTarget(owner.get(MARCH).html(), "history", ".budget-nav a[href^=/history]")).isEqualTo("/history/2027-02");
            assertThat(owner.get("/history?year=2027&month=3").status()).isEqualTo(400);
            assertThat(owner.get("/history?year=2026&month=12").status()).isEqualTo(302);
            assertFood(owner.get("/months/2027-01").html(), "24 000", "−2 000");
            assertFood(owner.get("/months/2027-02").html(), "24 000", "−3 000");
            assertFood(owner.get(MARCH).html(), "24 000", "−2 000");

            Document draft = owner.get(december).html();
            assertThat(draft.expectFirst("#plan-food").val()).isEqualTo("22 000");
            assertThat(draft.expectFirst("#amount-food").val()).isEqualTo("24 000");
            assertThat(draft.select(".history-share").eachText()).hasSize(10).containsOnly("—");
            assertThat(draft.expectFirst("#income").val()).isEmpty();
            assertThat(owner.saveHistory(draft, Map.of("amount-food", "36 000", "contributions", "2500")).status())
                    .isEqualTo(302);
            assertThat(owner.saveHistory(draft, Map.of("amount-food", "48000")).status()).isEqualTo(409);
            var oldMonth = owner.get("/months/2026-12").html();
            assertThat(oldMonth.expectFirst("#actual-income").text()).isEqualTo("0 ₽");
            assertThat(oldMonth.expectFirst("#actual-contributions").text()).isEqualTo("2 500 ₽");
            assertThat(oldMonth.expectFirst("#row-food .plan").text()).isEqualTo("22 000 ₽");

            for (String path : List.of(MARCH, "/months/2027-04", "/months/2028-01")) {
                var month = owner.get(path).html();
                assertFood(month, "25 000", "−14 000");
                assertThat(month.expectFirst("#plan-needs").text()).isEqualTo("41 000 ₽");
                assertThat(month.expectFirst("#row-housing .plan").text()).isEqualTo("13 000 ₽");
                assertThat(month.expectFirst("#row-health .plan").text()).isEqualTo("3 000 ₽");
                assertThat(month.expectFirst("#row-leisure .plan").text()).isEqualTo("11 400 ₽");
                assertThat(month.expectFirst("#row-travel .plan").text()).isEqualTo("7 600 ₽");
            }
            assertFood(owner.get("/months/2027-01").html(), "24 000", "−14 000");
            assertFood(owner.get("/months/2027-02").html(), "24 000", "−15 000");
            Document updatedReport = owner.get("/years/2027").html();
            assertThat(updatedReport.select("#row-food td").eachText())
                    .containsExactly("298 000 ₽", "54 000 ₽", "−244 000 ₽", "25 000 ₽ 12 из 12 мес.", "−14 000 ₽");
            assertFood(signedIn(app, "owner-b").get(MARCH).html(), "24 000", "−2 000");
        }
        try (var app = start()) {
            var owner = signedIn(app, "owner-a");
            assertFood(owner.get(MARCH).html(), "25 000", "−14 000");
            assertThat(owner.get(december).html().expectFirst("#amount-food").val()).isEqualTo("36 000");
        }
    }

    @Test
    void firstUseInJanuaryRefreshesThePlanBeforeEitherBudgetView() throws Exception {
        String december = "/months/2027-12";
        String january = "/months/2028-01";
        String february = "/months/2028-02";
        String report = "/years/2028";
        var categories = new HashMap<String, List<PlanDraft.Row>>();
        var draft = new PlanDraft("60000", "incomePercent", "40", List.of(
                new PlanDraft.Row("", "Продукты", "essential", "amount", "10000"),
                new PlanDraft.Row("", "Транспорт", "essential", "amount", "1000"),
                new PlanDraft.Row("", "Здоровье", "essential", "amount", "1500"),
                new PlanDraft.Row("", "Досуг", "discretionary", "poolPercent", "100")));
        try (var app = start(false, "2027-12")) {
            for (String name : List.of("owner-a", "owner-b")) {
                var owner = signedIn(app, name);
                assertThat(owner.plan(owner.get("/settings").html(), draft).status()).isEqualTo(204);
                var rows = settingsDraft(owner.get("/settings").html()).rows();
                categories.put(name, rows);
                String food = rows.getFirst().code();
                String transport = rows.get(1).code();
                assertThat(owner.saveHistory(owner.get("/history/2027-01").html(),
                        Map.of("plan-" + food, "132000", "amount-" + food, "132000")).status()).isEqualTo(302);
                Document edit = owner.get(december + "?edit=true").html();
                assertThat(edit.expectFirst("#row-" + food + " .plan").text()).isEqualTo("10 000 ₽");
                assertThat(owner.save(edit, Map.of("income", "55000", "amount-" + food, "12000",
                        "amount-" + transport, "12006")).status()).isEqualTo(302);
            }
        }

        String food = categories.get("owner-a").getFirst().code();
        String foodRow = "#row-" + food;
        String januaryRevision;
        try (var app = start(false, "2028-01")) {
            var owner = signedIn(app, "owner-a");
            assertThat(owner.get(report).html().expectFirst(foodRow + " .plan").text()).isEqualTo("144 000 ₽");
            Document januaryMonth = owner.get(january + "?edit=true").html();
            assertThat(januaryMonth.select(".plan").eachText())
                    .containsExactly("12 000 ₽", "1 001 ₽", "1 500 ₽", "21 499 ₽");
            assertThat(januaryMonth.expectFirst("#plan-income").text()).isEqualTo("60 000 ₽");
            assertThat(januaryMonth.expectFirst(foodRow + " .buffer").text()).isEqualTo("−2 000 ₽");
            januaryRevision = januaryMonth.expectFirst("input[name=planRevision]").val();

            var other = signedIn(app, "owner-b");
            String otherFoodRow = "#row-" + categories.get("owner-b").getFirst().code();
            assertThat(other.get(january).html().expectFirst(otherFoodRow + " .plan").text()).isEqualTo("12 000 ₽");
            assertThat(other.get(report).html().expectFirst(otherFoodRow + " .plan").text()).isEqualTo("144 000 ₽");
        }

        try (var app = start(false, "2028-02")) {
            var owner = signedIn(app, "owner-a");
            Document reopened = owner.get(january + "?edit=true").html();
            assertThat(reopened.select(".plan").eachText())
                    .containsExactly("12 000 ₽", "1 001 ₽", "1 500 ₽", "21 499 ₽");
            assertThat(reopened.expectFirst("input[name=planRevision]").val()).isEqualTo(januaryRevision);
            Document savedDecember = owner.get(december).html();
            assertThat(savedDecember.expectFirst(foodRow + " .plan").text()).isEqualTo("10 000 ₽");
            assertThat(savedDecember.expectFirst(foodRow + " .actual").text()).isEqualTo("12 000 ₽");
            assertThat(savedDecember.expectFirst("#actual-income").text()).isEqualTo("55 000 ₽");
            assertThat(reopened.expectFirst(foodRow + " .buffer").text()).isEqualTo("−2 000 ₽");
            assertThat(owner.get(february).html().expectFirst(foodRow + " .buffer").text()).isEqualTo("−2 000 ₽");

            String transport = categories.get("owner-a").get(1).code();
            assertThat(owner.saveHistory(owner.get("/history/2027-12").html(),
                    Map.of("amount-" + food, "24000", "amount-" + transport, "0")).status()).isEqualTo(302);
            assertThat(owner.get(february).html().select(".plan").eachText())
                    .containsExactly("13 000 ₽", "0 ₽", "1 500 ₽", "21 500 ₽");
            assertThat(owner.get(january).html().expectFirst(foodRow + " .plan").text()).isEqualTo("12 000 ₽");
        }
    }

    @Test
    void savedPriorYearExpensesRecalculateAllocationAndPreserveHistoricalActuals() throws Exception {
        try (var app = start(false)) {
            var owner = signedIn(app, "owner-a");
            var draft = new PlanDraft("101", "incomePercent", "50", List.of(
                    new PlanDraft.Row("", "Продукты", "essential", "amount", "40"),
                    new PlanDraft.Row("", "Досуг", "discretionary", "poolPercent", "60"),
                    new PlanDraft.Row("", "Поездки", "discretionary", "poolPercent", "40")));
            assertThat(owner.plan(owner.get("/settings").html(), draft).status()).isEqualTo(204);
            String food = settingsDraft(owner.get("/settings").html()).rows().getFirst().code();
            String december = "/history/2026-12";
            assertThat(owner.get(MARCH).html().expectFirst("#row-" + food + " .plan").text()).isEqualTo("40 ₽");
            assertThat(owner.saveHistory(owner.get(december).html(), Map.of("amount-" + food, "366")).status())
                    .isEqualTo(302);

            Document march = owner.get(MARCH).html();
            assertThat(march.expectFirst("#plan-income").text()).isEqualTo("101 ₽");
            assertThat(march.select(".plan").eachText()).containsExactly("31 ₽", "11 ₽", "8 ₽");
            assertAllocations(march, "51", "19");
            assertThat(owner.get("/months/2026-12").html().expectFirst("#row-" + food + " .actual").text())
                    .isEqualTo("366 ₽");
        }
    }

    @Test
    void explicitlySavedZeroExpensesCountAtRolloverAndAfterHistorySave() throws Exception {
        var draft = new PlanDraft("10000", "incomePercent", "40", List.of(
                new PlanDraft.Row("", "Транспорт", "essential", "amount", "1000"),
                new PlanDraft.Row("", "Здоровье", "essential", "amount", "1500"),
                new PlanDraft.Row("", "Досуг", "discretionary", "poolPercent", "100")));
        String health;
        try (var app = start(false, "2027-12")) {
            var owner = signedIn(app, "owner-a");
            assertThat(owner.plan(owner.get("/settings").html(), draft).status()).isEqualTo(204);
            var rows = settingsDraft(owner.get("/settings").html()).rows();
            String transport = rows.getFirst().code();
            health = rows.get(1).code();
            assertThat(owner.saveHistory(owner.get("/history/2027-01").html(),
                    Map.of("amount-" + transport, "0", "plan-" + health, "1500")).status()).isEqualTo(302);
        }

        try (var app = start(false, "2028-01")) {
            var owner = signedIn(app, "owner-a");
            String january = "/months/2028-01";
            assertThat(owner.get(january).html().select(".plan").eachText())
                    .containsExactly("0 ₽", "1 500 ₽", "4 500 ₽");
            assertThat(owner.saveHistory(owner.get("/history/2027-02").html(),
                    Map.of("amount-" + health, "0")).status()).isEqualTo(302);
            assertThat(owner.get(january).html().select(".plan").eachText())
                    .containsExactly("0 ₽", "0 ₽", "6 000 ₽");
        }
    }

    @Test
    void partialBackfillCommitsEachMonthAndRollsBackAnUnsuccessfulRecalculation() throws Exception {
        try (var app = start(false)) {
            var owner = signedIn(app, "owner-a");
            Document settings = owner.get("/settings").html();
            var food = new PlanDraft.Row("", "Продукты", "essential", "amount", "4\u00a0000\u00a0₽");
            var health = new PlanDraft.Row("", "Здоровье", "essential", "amount", "1000");
            var leisure = new PlanDraft.Row("", "Досуг", "discretionary", "poolPercent", "100");
            assertThat(owner.plan(settings, new PlanDraft("10\u00a0000\u00a0₽", "incomePercent", "40", List.of(food, health, leisure)))
                    .status()).isEqualTo(204);
            String code = settingsDraft(owner.get("/settings").html()).rows().getFirst().code();
            String planKey = "plan-" + code;
            String actualKey = "amount-" + code;
            String row = "#row-" + code;
            String january = "/history/2026-01";
            String december = "/history/2026-12";

            assertThat(owner.saveHistory(owner.get(january).html(), Map.of(planKey, "10000", actualKey, "12 006")).status())
                    .isEqualTo(302);
            Document marchAfterJanuary = owner.get(MARCH).html();
            assertThat(marchAfterJanuary.expectFirst(row + " .plan").text()).isEqualTo("1 001 ₽");
            assertThat(marchAfterJanuary.expectFirst(row + " .buffer").text()).isEqualTo("−2 006 ₽");
            assertThat(marchAfterJanuary.select(".plan").eachText()).containsExactly("1 001 ₽", "1 000 ₽", "3 999 ₽");

            Document draft = owner.get(december).html();
            var rejected = owner.saveHistory(draft, Map.of(planKey, "10000", actualKey, "23 994,50", "income", "60000"));
            assertThat(rejected.status()).isEqualTo(422);
            assertThat(rejected.html().expectFirst("#" + actualKey).val()).isEqualTo("23 994,50");

            var jdbc = app.getBean(org.springframework.jdbc.core.simple.JdbcClient.class);
            jdbc.sql("""
                    CREATE TRIGGER reject_recalculation BEFORE UPDATE OF plan ON category_month
                    WHEN NEW.period = '2027-03' AND NEW.plan <> OLD.plan
                    BEGIN SELECT RAISE(ABORT, 'fixture failure'); END
                    """).update();
            var decemberAmounts = Map.of(planKey, "10000", actualKey, "23994", "income", "60000");
            assertThat(owner.saveHistory(draft, decemberAmounts).status()).isEqualTo(500);
            assertThat(owner.get(december).html().expectFirst("#income").val()).isEmpty();
            assertThat(owner.get(december).html().expectFirst("#" + planKey).val()).isEmpty();
            assertThat(owner.get(MARCH).html().expectFirst(row + " .plan").text()).isEqualTo("1 001 ₽");
            assertThat(owner.get(MARCH).html().expectFirst(row + " .buffer").text()).isEqualTo("−2 006 ₽");

            jdbc.sql("DROP TRIGGER reject_recalculation").update();
            assertThat(owner.saveHistory(draft, decemberAmounts).status()).isEqualTo(302);
            assertThat(owner.get(MARCH).html().select(".plan").eachText()).containsExactly("3 000 ₽", "1 000 ₽", "2 000 ₽");
            assertThat(owner.get(MARCH).html().expectFirst(row + " .buffer").text()).isEqualTo("−16 000 ₽");
            Document saved = owner.get(december).html();
            assertThat(saved.expectFirst(row + " [data-history-share^=amount]").text()).isEqualTo("39,99 %");

            assertThat(owner.saveHistory(saved, Map.of(planKey, "11000")).status()).isEqualTo(302);
            assertThat(owner.get("/months/2026-12").html().expectFirst(row + " .plan").text()).isEqualTo("11 000 ₽");
            assertThat(owner.get(january).html().expectFirst("#" + planKey).val()).isEqualTo("10 000");
            var future = owner.get("/months/2028-01").html();
            assertThat(future.expectFirst(row + " .plan").text()).isEqualTo("3 000 ₽");
            assertThat(future.expectFirst(row + " .buffer").text()).isEqualTo("−15 000 ₽");
        }
    }

    private static void assertFood(Document month, String plan, String buffer) {
        assertThat(month.expectFirst("#row-food .plan").text()).isEqualTo(plan + " ₽");
        assertThat(month.expectFirst("#row-food .buffer").text()).isEqualTo(buffer + " ₽");
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private static PlanDraft settingsDraft(Document page) {
        String initial = page.expectFirst("#plan-form").attr("data-initial");
        return JSON.readValue(initial, PlanCalculator.Preview.class).draft();
    }

    private static void assertAllocations(Document month, String investments, String discretionary) {
        assertThat(month.expectFirst("#plan-investments").wholeText()).isEqualTo(investments + " ₽");
        assertThat(month.expectFirst("#plan-pool").wholeText()).isEqualTo(discretionary + " ₽");
    }

    private ConfigurableApplicationContext startReportTest(String profile, String currentMonth) {
        return startReportTest(reportTest(profile), currentMonth);
    }

    private ConfigurableApplicationContext startReportTest(SpringApplicationBuilder builder, String currentMonth) {
        return builder.run("--budget.current-month=" + currentMonth,
                "--spring.datasource.url=" + reportDatabaseUrl(),
                "--budget.owner-a-password=fixture-owner-a", "--budget.owner-b-password=fixture-owner-b",
                "--spring.main.banner-mode=off", "--logging.level.root=WARN");
    }

    private SpringApplicationBuilder reportTest(String profile) {
        return new SpringApplicationBuilder(FinanceLabApplication.class).profiles(profile)
                .contextFactory(webType -> new GenericWebApplicationContext(new MockServletContext()));
    }

    private String reportDatabaseUrl() {
        return "jdbc:sqlite:" + directory.resolve("report.sqlite");
    }

    private ConfigurableApplicationContext start() {
        return start(true);
    }

    private ConfigurableApplicationContext start(boolean demo) {
        return start(demo, "2027-03");
    }

    private ConfigurableApplicationContext start(boolean demo, String currentMonth) {
        var builder = new SpringApplicationBuilder(FinanceLabApplication.class);
        builder.profiles(demo ? "demo" : "fixture");
        return builder.run("--budget.current-month=" + currentMonth,
                "--server.port=0", "--server.address=127.0.0.1",
                "--spring.datasource.url=jdbc:sqlite:" + directory.resolve("budget.sqlite"),
                "--budget.owner-a-password=fixture-owner-a", "--budget.owner-b-password=fixture-owner-b",
                "--spring.main.banner-mode=off", "--logging.level.root=WARN");
    }

    private ConfigurableApplicationContext startPilot(String password, String... options) {
        return startPilot(new SpringApplicationBuilder(FinanceLabApplication.class), password, options);
    }

    private SpringApplicationBuilder mockPilot() {
        return new SpringApplicationBuilder(FinanceLabApplication.class)
                .contextFactory(webType -> new GenericWebApplicationContext(new MockServletContext()));
    }

    private static ResultActions pilotLogin(MockMvc mvc, String username, String password) throws Exception {
        var session = new MockHttpSession();
        var login = mvc.perform(get("/login").session(session)).andExpect(status().isOk()).andReturn();
        return mvc.perform(post("/login").session(session).param("username", username).param("password", password)
                .param("_csrf", csrf(Jsoup.parse(login.getResponse().getContentAsString(StandardCharsets.UTF_8)))));
    }

    private ConfigurableApplicationContext startPilot(SpringApplicationBuilder builder, String password, String... options) {
        var arguments = new ArrayList<>(List.of(
                "--budget.current-month=2027-03", "--server.port=0", "--server.address=127.0.0.1",
                "--BUDGET_DB=" + directory.resolve("pilot.sqlite"),
                "--BUDGET_PILOT_PASSWORD_HASH=" + new BCryptPasswordEncoder().encode(password),
                "--spring.main.banner-mode=off", "--logging.level.root=WARN"));
        arguments.addAll(List.of(options));
        return builder.run(arguments.toArray(String[]::new));
    }

    static Browser signedIn(ConfigurableApplicationContext app, String name) throws Exception {
        var browser = new Browser(app);
        browser.login(name, "fixture-" + name);
        return browser;
    }

    private static void assertMonth(Document html, String food, String spending, String remainder) {
        assertThat(html.expectFirst("#row-food .actual").wholeText()).isEqualTo(food + " ₽");
        assertThat(html.expectFirst("#spending").wholeText()).isEqualTo(spending + " ₽");
        assertThat(html.expectFirst("#row-food .remainder").wholeText()).isEqualTo(remainder + " ₽");
        assertThat(html.expectFirst("#row-food .plan").wholeText()).isEqualTo("24 000 ₽");
        assertThat(html.expectFirst("#row-food .buffer").wholeText()).isEqualTo("−2 000 ₽");
    }

    private static Document reviewPage(MockMvc mvc, String path) throws Exception {
        return Jsoup.parse(mvc.perform(get(path).principal(() -> "owner-a"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static void assertInvestmentFigures(Element account, String closingValue, String creditedIncome) {
        assertThat(account.expectFirst("input[name=closingValue]").val()).isEqualTo(closingValue);
        assertThat(account.expectFirst("input[name=creditedIncome]").val()).isEqualTo(creditedIncome);
    }

    private static String csrf(Document html) {
        return html.expectFirst("input[name=_csrf]").val();
    }

    private static String revision(Document html) {
        return html.expectFirst("input[name=revision]").val();
    }

    private static Map<String, String> monthFields(Document page) {
        Map<String, String> fields = new HashMap<>();
        for (var input : page.select("#month-form input[name]:not([disabled])")) {
            fields.put(input.attr("name"), input.val());
        }
        return fields;
    }

    record Page(int status, Document html, String location) { }

    static class Browser {
        private final URI base;
        private final HttpClient http = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();

        Browser(ConfigurableApplicationContext app) {
            base = URI.create("http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port"));
        }

        void login(String name, String password) throws IOException, InterruptedException {
            Document form = get("/login").html();
            assertThat(post("/login", Map.of("username", name, "password", password, "_csrf", csrf(form))).status())
                    .isEqualTo(302);
        }

        Page get(String path) throws IOException, InterruptedException {
            return request(HttpRequest.newBuilder(base.resolve(path)).GET().build());
        }

        RequestSample measure(String method, String path, int expectedStatus, String expectedRedirect) throws InterruptedException {
            var request = HttpRequest.newBuilder(base.resolve(path))
                    .timeout(Duration.ofSeconds(5))
                    .method(method, HttpRequest.BodyPublishers.noBody()).build();
            long start = System.nanoTime();
            boolean error;
            try {
                var response = http.send(request, HttpResponse.BodyHandlers.discarding());
                error = response.statusCode() != expectedStatus;
                if (expectedRedirect != null) {
                    error |= response.headers().firstValue("Location").map(request.uri()::resolve)
                            .filter(base.resolve(expectedRedirect)::equals).isEmpty();
                }
            } catch (IOException e) {
                error = true;
            }
            return new RequestSample(System.nanoTime() - start, error);
        }

        Page save(Document form, String draft) throws IOException, InterruptedException {
            return save(form, Map.of("amount-food", draft));
        }

        Page save(Document form, Map<String, String> edits) throws IOException, InterruptedException {
            var fields = monthFields(form);
            fields.putAll(edits);
            return post(form.expectFirst("#month-form").attr("action"), fields);
        }

        Page saveHistory(Document page, Map<String, String> edits) throws IOException, InterruptedException {
            var form = page.expectFirst("#history-form");
            Map<String, String> fields = new HashMap<>();
            for (var input : form.select("input[name]")) {
                fields.put(input.attr("name"), input.val());
            }
            fields.putAll(edits);
            return post(form.attr("action"), fields);
        }

        Page plan(Document page, PlanDraft draft) throws IOException, InterruptedException {
            var form = page.expectFirst("#plan-form");
            var save = new SettingsController.Save(form.attr("data-period"), Long.parseLong(form.attr("data-revision")), draft);
            return request(HttpRequest.newBuilder(base.resolve("/settings"))
                    .header(form.attr("data-csrf-header"), csrf(page))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(save))).build());
        }

        Page post(String path, Map<String, String> fields) throws IOException, InterruptedException {
            String body = fields.entrySet().stream()
                    .map(field -> field.getKey() + "=" + URLEncoder.encode(field.getValue(), StandardCharsets.UTF_8))
                    .collect(Collectors.joining("&"));
            return request(HttpRequest.newBuilder(base.resolve(path))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build());
        }

        Page postForm(Element form, Map<String, String> fields) throws IOException, InterruptedException {
            var data = new HashMap<>(fields);
            data.put("_csrf", form.expectFirst("input[name=_csrf]").val());
            return post(form.attr("action"), data);
        }

        private Page request(HttpRequest request) throws IOException, InterruptedException {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Page(response.statusCode(), Jsoup.parse(response.body()),
                    response.headers().firstValue("Location").orElse(""));
        }
    }
}
