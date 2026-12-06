package org.financelab.budget;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Reads and replaces one owner's committed monthly figures. */
@Repository
class MonthStore {
    record HistoricalCategory(String code, String name, long plan, long actual, boolean recorded,
                              boolean explicitPlan, boolean actualRecorded, long effectivePlan) {}
    record HistoricalEdit(String code, long plan, long actual, boolean actualProvided, boolean planProvided) {}
    record History(MonthBudget.Figures figures, long planRevision, List<HistoricalCategory> categories) {}

    record Cash(LocalDate date, long cardBalance, BigDecimal opening, BigDecimal balance) {}
    private record Reference(LocalDate date, long cardBalance, BigInteger legacyLaterMovement) {}

    private record Unpriced(YearMonth month, String currency) {}

    // Keep unresolved original amounts separate by valuation month and currency. Equal
    // movements on opposite sides of a calculation cancel even before a rate is available.
    private static class CashMovement {
        BigDecimal rubles;
        final Map<Unpriced, BigDecimal> unpriced = new HashMap<>();

        CashMovement(Number rubles) {
            this.rubles = new BigDecimal(rubles.toString());
        }

        void addOriginals(YearMonth month, Map<String, List<ExchangeRates.Part>> fields, boolean reverse) {
            fields.forEach((field, parts) -> {
                boolean inflow = field.equals("income") != reverse;
                for (var part : parts) {
                    BigDecimal converted = part.rubles();
                    if (converted == null) {
                        unpriced.merge(new Unpriced(month, part.currency()),
                                inflow ? part.amount() : part.amount().negate(), BigDecimal::add);
                    } else {
                        rubles = rubles.add(inflow ? converted : converted.negate());
                    }
                }
            });
        }

        void accumulate(CashMovement movement, boolean subtract) {
            rubles = subtract ? rubles.subtract(movement.rubles) : rubles.add(movement.rubles);
            movement.unpriced.forEach((key, amount) ->
                    unpriced.merge(key, subtract ? amount.negate() : amount, BigDecimal::add));
        }

        BigDecimal total() {
            return unpriced.values().stream().anyMatch(amount -> amount.signum() != 0)
                    ? null : ExchangeRates.money(rubles);
        }
    }

    @Transactional
    public void reconcile(String owner, LocalDate date, long cardBalance) {
        // Before an owner's first snapshot, past-month entries belong to their budget month.
        // Keep the day for same-month entries and preserve new movements after the snapshot.
        for (String table : List.of("cash_movement", "cash_unpriced_movement")) {
            jdbc.sql("UPDATE " + table + """
                       SET effective_date = date(period || '-01', '+1 month', '-1 day')
                     WHERE owner = :owner AND substr(effective_date, 1, 7) > period
                       AND NOT EXISTS (SELECT 1 FROM cash_reconciliation WHERE owner = :owner)
                    """).param("owner", owner).update();
        }
        // Older databases have only an aggregate for edits after the original reference.
        jdbc.sql("""
                INSERT INTO cash_movement (owner, period, effective_date, amount)
                SELECT owner, substr(reference_date, 1, 7), date(reference_date, '+1 day'), later_movement
                  FROM cash_reconciliation WHERE owner = ? AND later_movement <> '0'
                """).param(owner).update();
        jdbc.sql("""
                INSERT INTO cash_reconciliation (owner, reference_date, card_balance, later_movement)
                VALUES (?, ?, ?, '0')
                ON CONFLICT (owner) DO UPDATE SET reference_date = excluded.reference_date,
                    card_balance = excluded.card_balance, later_movement = '0'
                """).params(owner, date.toString(), cardBalance).update();
    }

    @Transactional(readOnly = true)
    public Cash cash(String owner, YearMonth month) {
        var reference = reference(owner).orElse(null);
        if (reference == null) return null;
        YearMonth referenceMonth = YearMonth.from(reference.date());
        if (month.isBefore(referenceMonth)) return null;
        var throughReference = movement(owner, referenceMonth);
        var balance = new CashMovement(reference.cardBalance());
        balance.rubles = balance.rubles.add(new BigDecimal(reference.legacyLaterMovement()));
        jdbc.sql("""
                SELECT amount FROM cash_movement WHERE owner = ? AND period <= ? AND effective_date > ?
                """).params(owner, referenceMonth.toString(), reference.date().toString()).query(rs -> {
                    balance.rubles = balance.rubles.add(new BigDecimal(rs.getString("amount")));
                });
        jdbc.sql("""
                SELECT period, currency, amount FROM cash_unpriced_movement
                 WHERE owner = ? AND period <= ? AND effective_date > ?
                """).params(owner, referenceMonth.toString(), reference.date().toString()).query(rs -> {
                    var key = new Unpriced(YearMonth.parse(rs.getString("period")), rs.getString("currency"));
                    balance.unpriced.merge(key, new BigDecimal(rs.getString("amount")), BigDecimal::add);
                });
        balance.accumulate(throughReference, true);
        BigDecimal opening = balance.total();
        balance.accumulate(month.equals(referenceMonth) ? throughReference : movement(owner, month), false);
        return new Cash(reference.date(), reference.cardBalance(), opening, balance.total());
    }

    LocalDate reconciliationDate(String owner) {
        return reference(owner).map(Reference::date).orElse(null);
    }

    private Optional<Reference> reference(String owner) {
        return jdbc.sql("SELECT reference_date, card_balance, later_movement FROM cash_reconciliation WHERE owner = ?")
                .param(owner).query((rs, i) -> new Reference(LocalDate.parse(rs.getString(1)), rs.getLong(2),
                        new BigInteger(rs.getString(3)))).optional();
    }

    private CashMovement movement(String owner, YearMonth through) {
        BigInteger base = jdbc.sql("""
                SELECT income, contributions FROM month_actuals WHERE owner = :owner AND period <= :period
                UNION ALL
                SELECT 0, actual FROM category_month WHERE owner = :owner AND period <= :period
                """).param("owner", owner).param("period", through.toString())
                .query((rs, i) -> net(rs.getLong(1), rs.getLong(2))).list().stream()
                .reduce(BigInteger.ZERO, BigInteger::add);
        var result = new CashMovement(base);
        currencies.budgetRange(owner, YearMonth.of(1, 1), through)
                .forEach((month, fields) -> result.addOriginals(month, fields, false));
        return result;
    }

    private static BigInteger net(long income, long outflow) {
        return BigInteger.valueOf(income).subtract(BigInteger.valueOf(outflow));
    }

    private void trackMovement(String owner, YearMonth month, LocalDate correction, BigInteger baseChange,
                               Map<String, List<ExchangeRates.Part>> previous,
                               Map<String, List<ExchangeRates.Part>> submitted) {
        LocalDate referenceDate = reconciliationDate(owner);
        if (correction != null && (referenceDate == null || !correction.isBefore(referenceDate))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, InterfaceLanguage.text("ui.the-reconciliation-date-has-changed"));
        }
        var change = new CashMovement(baseChange);
        change.addOriginals(month, previous, true);
        change.addOriginals(month, submitted, false);

        LocalDate effectiveDate = correction;
        if (effectiveDate == null) {
            LocalDate today = period.todayInMoscow();
            effectiveDate = today;
            // A save on the reference day follows the already recorded card snapshot.
            if (today.equals(referenceDate)) {
                effectiveDate = effectiveDate.plusDays(1);
            }
        }
        if (change.rubles.signum() != 0) {
            jdbc.sql("INSERT INTO cash_movement (owner, period, effective_date, amount) VALUES (?, ?, ?, ?)")
                    .params(owner, month.toString(), effectiveDate.toString(),
                            change.rubles.stripTrailingZeros().toPlainString()).update();
        }
        for (var entry : change.unpriced.entrySet()) {
            if (entry.getValue().signum() == 0) continue;
            jdbc.sql("INSERT INTO cash_unpriced_movement (owner, period, effective_date, currency, amount) VALUES (?, ?, ?, ?, ?)")
                    .params(owner, month.toString(), effectiveDate.toString(), entry.getKey().currency(),
                            entry.getValue().toPlainString()).update();
        }
    }

    private final PlanStore plans;
    private final BudgetPeriod period;
    private final JdbcClient jdbc;
    private final String readMonthSql;
    private final String readYearPlansSql;
    private final String readHistorySql;
    private final String replaceMonthSql;

    private final CurrencyBalances currencies;

    MonthStore(JdbcClient jdbc, PlanStore plans, BudgetPeriod period, CurrencyBalances currencies) throws IOException {
        this.plans = plans;
        this.currencies = currencies;
        this.period = period;
        this.jdbc = jdbc;
        var categoryPlanPeriods = new ClassPathResource("sql/queries/category-plan-periods.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        var effectiveMonthRates = categoryPlanPeriods + new ClassPathResource("sql/queries/effective-category-rates.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        this.readMonthSql = effectiveMonthRates + new ClassPathResource("sql/queries/read-month.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        this.readYearPlansSql = categoryPlanPeriods + new ClassPathResource("sql/queries/read-year-plans.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        this.readHistorySql = effectiveMonthRates + new ClassPathResource("sql/queries/read-history.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        this.replaceMonthSql = new ClassPathResource("sql/queries/replace-month.sql").getContentAsString(StandardCharsets.UTF_8);
    }

    @Transactional
    public MonthBudget read(String owner, YearMonth month) {
        YearMonth current = period.current();
        plans.refreshForYear(owner, current);
        return read(owner, month, current, true, figures(owner, month));
    }

    private MonthBudget read(String owner, YearMonth month, YearMonth current, boolean withBuffer,
                             MonthBudget.Figures figures) {
        var terms = plans.terms(owner, month);
        var buffers = withBuffer ? openingBalances(owner, month.isBefore(current) ? month : current) : Map.<String, OpeningBalance>of();
        var categories = categoryRows(owner, month, current, terms)
                .query((rs, index) -> new MonthBudget.Category(rs.getString("category"), rs.getString("name"),
                        rs.getString("kind"), rs.getLong("plan"), rs.getLong("actual"),
                        rs.getBoolean("actual_recorded"), buffers.getOrDefault(rs.getString("category"), OpeningBalance.EMPTY).rubles()))
                .list();
        return new MonthBudget(terms, figures, categories);
    }

    record OpeningBalance(BigInteger rubles, boolean allActualsRecorded) {
        private static final OpeningBalance EMPTY = new OpeningBalance(BigInteger.ZERO, false);

        OpeningBalance plus(OpeningBalance next) {
            return new OpeningBalance(rubles.add(next.rubles), allActualsRecorded && next.allActualsRecorded);
        }
    }

    Map<String, OpeningBalance> openingBalances(String owner, YearMonth cutoff) {
        var balances = new HashMap<String, OpeningBalance>();
        jdbc.sql("""
                SELECT m.category, m.plan, m.actual, (m.actual <> 0 OR m.revision > 0 OR EXISTS (
                    SELECT 1 FROM budget_actual_fx f WHERE f.owner = m.owner AND f.period = m.period
                    AND f.field = 'amount-' || m.category
                )) AS recorded FROM category_month m WHERE m.owner = ? AND m.period < ?
                """).params(owner, cutoff.toString()).query(rs -> {
            var amount = BigInteger.valueOf(rs.getLong("plan")).subtract(BigInteger.valueOf(rs.getLong("actual")));
            balances.merge(rs.getString("category"), new OpeningBalance(amount, rs.getBoolean("recorded")), OpeningBalance::plus);
        });
        return balances;
    }

    JdbcClient.StatementSpec categoryRows(String owner, YearMonth month, YearMonth current, PlanStore.Terms terms) {
        var catalogue = month.isBefore(current) ? plans.terms(owner, current) : terms;
        return jdbc.sql(readMonthSql)
                .param("owner", owner).param("period", month.toString())
                .param("last", month.toString())
                .param("since", terms == null ? "" : terms.since())
                .param("catalogueSince", catalogue == null ? "" : catalogue.since());
    }

    @Transactional
    public YearReport readYear(String owner, int year, YearMonth current) {
        plans.refreshForYear(owner, current);
        YearMonth january = YearMonth.of(year, 1);
        YearMonth nextJanuary = january.plusYears(1);
        YearMonth cutoff = current.isBefore(nextJanuary) ? current : nextJanuary;
        YearMonth averageStart = cutoff.minusMonths(12);

        var figuresByMonth = new HashMap<YearMonth, MonthBudget.Figures>();
        jdbc.sql(FIGURES_SQL + """
                 AND (m.period BETWEEN ? AND ? OR m.period BETWEEN ? AND ?)
                """).params(owner, january.toString(), january.withMonth(12).toString(),
                        averageStart.toString(), cutoff.minusMonths(1).toString())
                .query(rs -> {
                    figuresByMonth.put(YearMonth.parse(rs.getString("period")), mapFigures(rs));
                });

        var months = new ArrayList<YearReport.Month>(12);
        var categories = new LinkedHashMap<String, YearReport.Category>();
        var totals = YearReport.Actuals.ZERO;
        BigInteger investmentPlan = BigInteger.ZERO;
        for (int index = 0; index < 12; index++) {
            YearMonth month = january.plusMonths(index);
            MonthBudget budget = read(owner, month, current, false, figuresByMonth.getOrDefault(month, EMPTY_FIGURES));
            YearReport.Actuals actuals = YearReport.Actuals.from(budget);
            months.add(new YearReport.Month(month, actuals));
            totals = totals.plus(actuals);
            if (budget.terms() != null) {
                investmentPlan = investmentPlan.add(BigInteger.valueOf(budget.allocation().investments()));
            }
            for (var row : budget.categories()) {
                var category = categories.computeIfAbsent(row.code(), code -> YearReport.Category.empty(code, row.name()));
                categories.put(row.code(), category.withMonth(row));
            }
        }

        var spendingByMonth = new HashMap<YearMonth, BigInteger>();
        // Carry recorded plans forward, including records from earlier years.
        jdbc.sql("""
                SELECT m.period, m.category, c.name, m.plan, m.actual, m.revision
                  FROM category_month m JOIN category c ON c.code = m.category
                 WHERE m.owner = ? AND m.period <= ?
                """).params(owner, cutoff.minusMonths(1).toString()).query(rs -> {
            String code = rs.getString("category");
            String name = rs.getString("name");
            var category = categories.computeIfAbsent(code, key -> YearReport.Category.empty(key, name));
            var actual = BigInteger.valueOf(rs.getLong("actual"));
            var balance = BigInteger.valueOf(rs.getLong("plan")).subtract(actual);
            category = category.withBalance(balance);
            YearMonth month = YearMonth.parse(rs.getString("period"));
            // Legacy plan rows have zero actuals and no actual revision.
            if (!month.isBefore(averageStart) && (actual.signum() != 0 || rs.getLong("revision") > 0)) {
                category = category.withRecordedActual(actual);
                spendingByMonth.merge(month, actual, BigInteger::add);
            }
            categories.put(code, category);
        });
        jdbc.sql(readYearPlansSql).param("owner", owner).param("january", january.toString())
                .param("last", nextJanuary.minusMonths(1).toString()).query(rs -> {
                    String code = rs.getString("category");
                    String name = rs.getString("name");
                    var category = categories.computeIfAbsent(code, key -> YearReport.Category.empty(key, name));
                    var first = YearMonth.parse(rs.getString("first_month"));
                    String nextMonth = rs.getString("next_month");
                    var next = nextMonth == null ? nextJanuary : YearMonth.parse(nextMonth);
                    long monthsAtRate = first.until(next, ChronoUnit.MONTHS);
                    var plan = BigInteger.valueOf(rs.getLong("plan")).multiply(BigInteger.valueOf(monthsAtRate));
                    categories.put(code, category.withPlan(plan));
                });
        BigInteger spendingPlan = categories.values().stream().map(YearReport.Category::plan)
                .reduce(BigInteger.ZERO, BigInteger::add);
        var incomeAverage = YearReport.Average.EMPTY;
        var contributionsAverage = YearReport.Average.EMPTY;
        var spendingAverage = YearReport.Average.EMPTY;
        var averageMonths = new ArrayList<YearMonth>(12);
        for (YearMonth month = averageStart; month.isBefore(cutoff); month = month.plusMonths(1)) {
            var figures = figuresByMonth.getOrDefault(month, EMPTY_FIGURES);
            if (figures.incomeRecorded()) {
                incomeAverage = incomeAverage.withMonth(BigInteger.valueOf(figures.income()));
            }
            if (figures.contributionsRecorded()) {
                contributionsAverage = contributionsAverage.withMonth(BigInteger.valueOf(figures.contributions()));
            }
            var spending = spendingByMonth.get(month);
            if (figures.incomeRecorded() || figures.contributionsRecorded() || spending != null) {
                averageMonths.add(month);
            }
            if (spending != null) spendingAverage = spendingAverage.withMonth(spending);
        }

        return new YearReport(year, cutoff, averageStart, List.copyOf(months), List.copyOf(averageMonths),
                totals, incomeAverage,
                spendingAverage, contributionsAverage, spendingPlan, investmentPlan, List.copyOf(categories.values()));
    }

    @Transactional
    public History readHistory(String owner, YearMonth month) {
        YearMonth current = period.currentInMoscow();
        plans.refreshForYear(owner, current);
        var terms = plans.terms(owner, current);
        var categories = jdbc.sql(readHistorySql)
                .param("owner", owner).param("period", month.toString()).param("since", terms == null ? "" : terms.since())
                .param("last", month.withMonth(12).toString())
                .query((rs, index) -> new HistoricalCategory(rs.getString("category"), rs.getString("name"),
                        rs.getLong("plan"), rs.getLong("actual"), rs.getBoolean("recorded"),
                        rs.getBoolean("explicit_plan"), rs.getBoolean("actual_recorded"), rs.getLong("effective_plan"))).list();
        return new History(figures(owner, month), terms == null ? 0 : terms.revision(), categories);
    }

    MonthBudget.Figures figures(String owner, YearMonth month) {
        return savedFigures(owner, month).orElse(EMPTY_FIGURES);
    }

    Optional<MonthBudget.Figures> savedFigures(String owner, YearMonth month) {
        return jdbc.sql(FIGURES_SQL + " AND m.period = ?").params(owner, month.toString())
                .query((rs, i) -> mapFigures(rs)).optional();
    }

    // A legacy nonzero value proves entry. The monthly revision only proves a save occurred.
    private static final String FIGURES_SQL = """
            SELECT m.income, m.contributions, m.revision,
                   (m.income <> 0 OR coalesce(r.income_recorded, 0)) AS income_recorded,
                   (m.contributions <> 0 OR coalesce(r.contributions_recorded, 0)) AS contributions_recorded,
                   m.period
              FROM month_actuals m LEFT JOIN month_figure_recording r USING (owner, period)
             WHERE m.owner = ?
            """;
    private static final MonthBudget.Figures EMPTY_FIGURES = new MonthBudget.Figures(0, 0, 0, false, false);

    private static MonthBudget.Figures mapFigures(ResultSet rs) throws SQLException {
        return new MonthBudget.Figures(rs.getLong(1), rs.getLong(2), rs.getLong(3),
                rs.getBoolean(4), rs.getBoolean(5));
    }

    @Transactional
    public boolean replace(String owner, YearMonth month, MonthBudget saved, long revision, MonthActuals actuals) {
        return replace(owner, month, saved, revision, actuals, null);
    }

    @Transactional
    public boolean replace(String owner, YearMonth month, MonthBudget saved, long revision, MonthActuals actuals,
                           LocalDate correction) {
        return replace(owner, month, saved, revision, actuals, correction, currencies.budget(owner, month));
    }

    @Transactional
    public boolean replace(String owner, YearMonth month, MonthBudget saved, long revision, MonthActuals actuals,
                           LocalDate correction, Map<String, List<ExchangeRates.Part>> foreign) {
        var previous = currencies.budget(owner, month);
        boolean currencyChanged = !foreign.equals(previous);
        var figures = submittedFigures(recordedBase(actuals.income(), foreign, "income"),
                recordedBase(actuals.contributions(), foreign, "contributions"), revision);
        boolean changed = currencyChanged || !figures.equals(saved.figures())
                || saved.categories().stream().anyMatch(row -> {
                    Long actual = recordedBase(actuals.spending().get(row.code()), foreign, "amount-" + row.code());
                    return actual != null && (!row.actualRecorded() || row.actual() != actual);
                });
        if (!claim(owner, month, month, revision, saved.planRevision(), figures, changed ? revision + 1 : revision)) {
            return false;
        }

        BigInteger change = net(figures.income(), figures.contributions())
                .subtract(net(saved.figures().income(), saved.figures().contributions()));
        for (var row : saved.categories()) {
            Long actual = recordedBase(actuals.spending().get(row.code()), foreign, "amount-" + row.code());
            if (actual == null && !row.actualRecorded()) continue;
            change = change.add(net(row.actual(), actual == null ? 0 : actual));
            saveCategory(owner, month, row.code(), row.plan(), actual == null ? 0 : actual, false,
                    actual == null ? 0 : 1);
        }
        if (currencyChanged) currencies.saveBudget(owner, month, foreign);
        trackMovement(owner, month, correction, change, previous, foreign);
        if (changed) refreshPlan(owner, month, period.current());
        return true;
    }

    @Transactional
    public boolean replaceHistory(String owner, YearMonth month, History saved, Long income, Long contributions,
                                  List<HistoricalEdit> categories, LocalDate correction) {
        return replaceHistory(owner, month, saved, income, contributions, categories, correction,
                currencies.budget(owner, month));
    }

    @Transactional
    public boolean replaceHistory(String owner, YearMonth month, History saved, Long income, Long contributions,
                                  List<HistoricalEdit> categories, LocalDate correction,
                                  Map<String, List<ExchangeRates.Part>> foreign) {
        YearMonth current = period.currentInMoscow();
        long revision = saved.figures().revision();
        var figures = submittedFigures(recordedBase(income, foreign, "income"),
                recordedBase(contributions, foreign, "contributions"), revision);
        if (!month.isBefore(current) || !claim(owner, month, current, revision, saved.planRevision(), figures, revision + 1)) {
            return false;
        }
        for (var row : categories) {
            int initialRevision = row.actualProvided() ? 1 : 0;
            saveCategory(owner, month, row.code(), row.plan(), row.actual(), row.planProvided(), initialRevision);
        }
        BigInteger change = net(figures.income(), figures.contributions()).subtract(net(saved.figures().income(), saved.figures().contributions()));
        change = change.add(saved.categories().stream().map(row -> BigInteger.valueOf(row.actual()))
                .reduce(BigInteger.ZERO, BigInteger::add));
        change = change.subtract(categories.stream().map(row -> BigInteger.valueOf(row.actual()))
                .reduce(BigInteger.ZERO, BigInteger::add));
        var previous = currencies.budget(owner, month);
        currencies.saveBudget(owner, month, foreign);
        trackMovement(owner, month, correction, change, previous, foreign);
        refreshPlan(owner, month, current);
        return true;
    }

    private static Long recordedBase(Long amount, Map<String, List<ExchangeRates.Part>> additions, String key) {
        return amount == null && additions.containsKey(key) ? Long.valueOf(0) : amount;
    }

    private static MonthBudget.Figures submittedFigures(Long income, Long contributions, long revision) {
        return new MonthBudget.Figures(income == null ? 0 : income, contributions == null ? 0 : contributions,
                revision, income != null, contributions != null);
    }

    private boolean claim(String owner, YearMonth month, YearMonth settingsMonth, long revision, long planRevision,
                          MonthBudget.Figures figures, long nextRevision) {
        int claimed = jdbc.sql(replaceMonthSql).param("owner", owner).param("period", month.toString())
                .param("income", figures.income()).param("contributions", figures.contributions())
                .param("revision", revision).param("nextRevision", nextRevision)
                .param("settingsPeriod", settingsMonth.toString()).param("planRevision", planRevision).update();
        if (claimed != 1) return false;
        jdbc.sql("""
                INSERT INTO month_figure_recording (owner, period, income_recorded, contributions_recorded)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (owner, period) DO UPDATE SET income_recorded = excluded.income_recorded,
                    contributions_recorded = excluded.contributions_recorded
                """).params(owner, month.toString(), figures.incomeRecorded(), figures.contributionsRecorded()).update();
        return true;
    }

    private void saveCategory(String owner, YearMonth month, String category, long plan, long actual,
                              boolean explicitPlan, int initialRevision) {
        String period = month.toString();
        if (explicitPlan) {
            jdbc.sql("""
                    INSERT INTO category_plan_inception (owner, category, since)
                    SELECT owner, category, since FROM inferred_category_plan_inception
                     WHERE owner = ? AND category = ? AND since > ?
                    ON CONFLICT (owner, category) DO NOTHING
                    """).params(owner, category, period).update();
            jdbc.sql("DELETE FROM category_month_inherited_plan WHERE owner = ? AND period = ? AND category = ?")
                    .params(owner, period, category).update();
        } else {
            jdbc.sql("""
                    INSERT INTO category_month_inherited_plan (owner, period, category)
                    SELECT ?, ?, ? WHERE NOT EXISTS (
                        SELECT 1 FROM category_month WHERE owner = ? AND period = ? AND category = ?
                    )
                    """).params(owner, period, category, owner, period, category).update();
        }
        jdbc.sql("""
                INSERT INTO category_month (owner, period, category, plan, actual, revision) VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (owner, period, category) DO UPDATE
                   SET plan = CASE WHEN ? THEN excluded.plan ELSE category_month.plan END,
                       revision = CASE WHEN category_month.actual <> excluded.actual THEN category_month.revision + 1
                                       WHEN excluded.actual = 0 THEN max(category_month.revision, excluded.revision)
                                       ELSE category_month.revision END,
                       actual = excluded.actual
                """).params(owner, period, category, plan, actual, initialRevision, explicitPlan).update();
    }

    private void refreshPlan(String owner, YearMonth savedMonth, YearMonth current) {
        if (savedMonth.getYear() == current.getYear() - 1) {
            plans.recalculateFromHistory(owner, current);
        }
    }
}
