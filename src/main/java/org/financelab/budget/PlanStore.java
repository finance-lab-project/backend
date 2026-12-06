package org.financelab.budget;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
class PlanStore {
    record Terms(String since, long income, Fraction target, long revision) {}
    record Settings(long revision, PlanDraft draft) {}

    private enum Write { ROLLOVER, HISTORY, SETTINGS }

    private final JdbcClient jdbc;
    private final CurrencyBalances currencies;
    private final String saveSettingsSql;

    PlanStore(JdbcClient jdbc, CurrencyBalances currencies) throws IOException {
        this.jdbc = jdbc;
        this.currencies = currencies;
        saveSettingsSql = new ClassPathResource("sql/queries/save-settings.sql").getContentAsString(StandardCharsets.UTF_8);
    }

    Terms terms(String owner, YearMonth month) {
        return jdbc.sql("""
                SELECT since, income, target, revision FROM planning_settings
                 WHERE owner = ? AND since <= ? ORDER BY since DESC LIMIT 1
                """).params(owner, month.toString())
                .query((r, i) -> new Terms(r.getString(1), r.getLong(2), Fraction.read(r.getString(3)), r.getLong(4)))
                .optional().orElse(null);
    }

    @Transactional
    public Settings read(String owner, YearMonth current) {
        refreshForYear(owner, current);
        return savedSettings(owner, current);
    }

    private Settings savedSettings(String owner, YearMonth month) {
        Terms terms = terms(owner, month);
        if (terms == null) return new Settings(0, PlanDraft.empty());
        List<PlanDraft.Row> rows = jdbc.sql("""
                SELECT category, name, kind, unit, value FROM planning_category
                 WHERE owner = ? AND since = ? ORDER BY addition_order
                """).params(owner, terms.since())
                .query((r, i) -> new PlanDraft.Row(r.getString(1), r.getString(2), r.getString(3),
                        r.getString(4), r.getString(5))).list();
        return new Settings(terms.revision(), new PlanDraft(Long.toString(terms.income()), "fraction", terms.target().stored(), rows));
    }

    // Claim the new snapshot before reading history so simultaneous requests share one refresh.
    void refreshForYear(String owner, YearMonth current) {
        YearMonth january = current.withMonth(1);
        int added = jdbc.sql("""
                INSERT INTO planning_settings (owner, since, income, target, revision)
                SELECT owner, :january, income, target, revision + 1
                  FROM (
                    SELECT owner, since, income, target, revision FROM planning_settings
                     WHERE owner = :owner AND since <= :current ORDER BY since DESC LIMIT 1
                  )
                 WHERE since < :january
                """).param("owner", owner).param("current", current.toString())
                .param("january", january.toString()).update();
        if (added == 0) return;

        PlanDraft saved = savedSettings(owner, january.minusMonths(1)).draft();
        var plan = PlanCalculator.evaluate(withHistoricalAverages(owner, january, saved));
        // Rollover records settings only. Existing month rows retain their recorded plans.
        saveCategories(owner, january.toString(), plan, Write.ROLLOVER,
                decemberOverrides(owner, january, january.toString(), true));
    }

    // Preview the same effective January rates when a read arrives before a write has materialized rollover.
    Map<String, Long> projectedJanuaryRates(String owner, YearMonth selected, YearMonth current) {
        YearMonth january = current.withMonth(1);
        if (selected.isBefore(january)) return Map.of();
        var terms = terms(owner, current);
        if (terms == null || terms.since().compareTo(january.toString()) >= 0) return Map.of();

        var saved = savedSettings(owner, january.minusMonths(1)).draft();
        var preview = PlanCalculator.evaluate(withHistoricalAverages(owner, january, saved));
        var previousAmounts = new HashMap<String, Long>();
        jdbc.sql("SELECT category, plan FROM planning_category WHERE owner = ? AND since = ?")
                .params(owner, terms.since()).query(rs -> {
                    previousAmounts.put(rs.getString("category"), rs.getLong("plan"));
                });
        var overrides = decemberOverrides(owner, january, january.toString(), true);
        var projected = new HashMap<String, Long>();
        for (int i = 0; i < preview.draft().rows().size(); i++) {
            var row = preview.draft().rows().get(i);
            long amount = Long.parseLong(preview.fields().get(i).amount());
            // An unchanged rate is copied and yields to the last explicit monthly override.
            if (!overrides.contains(row.code()) && (!row.equals(saved.rows().get(i))
                    || amount != previousAmounts.get(row.code()))) {
                projected.put(row.code(), amount);
            }
        }
        return projected;
    }

    // Called within the month write transaction so the new plans and historical figures commit together.
    void recalculateFromHistory(String owner, YearMonth current) {
        Settings settings = savedSettings(owner, current);
        PlanDraft saved = settings.draft();
        YearMonth january = current.withMonth(1);
        var terms = terms(owner, current);
        if (terms == null) return;
        String since = terms.since();
        // Backdating an override can also supersede an already calculated January rate.
        jdbc.sql("""
                INSERT INTO planning_category_rollover_copy (owner, since, category)
                SELECT a.owner, a.since, a.category FROM planning_automatic_category_rate a
                  JOIN category_month m ON m.owner = a.owner AND m.category = a.category AND m.period = :december
                 WHERE a.owner = :owner AND a.since BETWEEN :january AND :current
                   AND NOT EXISTS (
                       SELECT 1 FROM category_month_inherited_plan i
                        WHERE i.owner = m.owner AND i.period = m.period AND i.category = m.category
                   )
                   AND NOT EXISTS (
                       SELECT 1 FROM category_plan_inception s
                        WHERE s.owner = m.owner AND s.category = m.category AND s.since > m.period
                   )
                ON CONFLICT DO NOTHING
                """).param("december", january.minusMonths(1).toString()).param("owner", owner)
                .param("january", january.toString()).param("current", current.toString()).update();
        PlanDraft updated = withHistoricalAverages(owner, january, saved);
        if (updated.rows().equals(saved.rows())) return;

        var overrides = decemberOverrides(owner, january, since, false);
        if (!save(owner, current, settings.revision(), PlanCalculator.evaluate(updated), Write.HISTORY, overrides)) {
            throw new IllegalStateException("Planning settings changed during the historical save.");
        }
    }

    private Set<String> decemberOverrides(String owner, YearMonth january, String since, boolean firstRollover) {
        // A December history override stays effective across an automatic refresh of its rollover.
        return Set.copyOf(jdbc.sql("""
                SELECT m.category FROM category_month m
                 WHERE m.owner = :owner AND m.period = :december
                   AND NOT EXISTS (
                       SELECT 1 FROM category_month_inherited_plan i
                        WHERE i.owner = m.owner AND i.period = m.period AND i.category = m.category
                   )
                   AND NOT EXISTS (
                       SELECT 1 FROM category_plan_inception s
                        WHERE s.owner = m.owner AND s.category = m.category AND s.since > m.period
                   )
                   AND (:firstRollover OR EXISTS (
                       SELECT 1 FROM planning_category_rollover_copy c
                        WHERE c.owner = m.owner AND c.since = :since AND c.category = m.category
                   ))
                """).param("owner", owner).param("december", january.minusMonths(1).toString())
                .param("since", since).param("firstRollover", firstRollover).query(String.class).list());
    }

    private PlanDraft withHistoricalAverages(String owner, YearMonth january, PlanDraft saved) {
        if (saved.rows().isEmpty()) return saved;

        YearMonth first = january.minusYears(1);
        YearMonth last = january.minusMonths(1);
        var originals = currencies.budgetRange(owner, first, last).values();
        Map<String, BigInteger> totals = new HashMap<>();
        // Explicit zero expenses count as history and have a positive revision.
        jdbc.sql("""
                SELECT category, actual FROM category_month
                 WHERE owner = ? AND period >= ? AND period < ? AND (actual <> 0 OR revision > 0)
                """).params(owner, first.toString(), january.toString())
                .query(rs -> {
                    totals.merge(rs.getString("category"), BigInteger.valueOf(rs.getLong("actual")), BigInteger::add);
                });
        List<PlanDraft.Row> rows = saved.rows().stream().map(row -> {
            if (!"essential".equals(row.group())) return row;
            String key = "amount-" + row.code();
            var parts = originals.stream().flatMap(fields -> fields.getOrDefault(key, List.of()).stream()).toList();
            var base = totals.get(row.code());
            if (base == null && parts.isEmpty()) return row;
            var total = currencies.budgetTotal(last, base, parts).total();
            if (total == null) return row;
            var monthly = total.divide(BigDecimal.valueOf(12), 0, RoundingMode.HALF_UP).max(BigDecimal.ZERO);
            if (monthly.compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) > 0) return row;
            return row.withValue("amount", monthly.toPlainString());
        }).toList();
        return new PlanDraft(saved.income(), saved.targetUnit(), saved.targetValue(), rows);
    }

    @Transactional
    public boolean save(String owner, YearMonth month, long revision, PlanCalculator.Preview plan) {
        return save(owner, month, revision, plan, Write.SETTINGS, Set.of());
    }

    private boolean save(String owner, YearMonth month, long revision, PlanCalculator.Preview plan,
                         Write write, Set<String> overrides) {
        PlanDraft draft = plan.draft();
        String since = month.toString();
        // Acquire the write transaction and compare the version before changing any category or month.
        int changed = jdbc.sql(saveSettingsSql).param("owner", owner).param("period", since)
                .param("income", Rubles.parse(draft.income())).param("target", draft.targetValue())
                .param("revision", revision).update();
        if (changed == 0) return false;
        saveCategories(owner, since, plan, write, overrides);
        return true;
    }

    private void saveCategories(String owner, String since, PlanCalculator.Preview plan,
                                Write write, Set<String> overrides) {
        boolean recordMonth = write == Write.SETTINGS;
        PlanDraft draft = plan.draft();
        record Rate(String group, String unit, String value, long amount) {}
        record Previous(Rate rate, boolean copied, boolean automatic) {}
        Map<String, Previous> previousRates = new HashMap<>();
        jdbc.sql("""
                SELECT p.category, p.kind, p.unit, p.value, p.plan,
                       (c.category IS NOT NULL OR (p.since < :since AND NOT :recordMonth)) AS copied,
                       a.category IS NOT NULL AS automatic
                  FROM planning_category p
                  LEFT JOIN planning_category_rollover_copy c USING (owner, since, category)
                  LEFT JOIN planning_automatic_category_rate a USING (owner, since, category)
                 WHERE p.owner = :owner AND p.since = (
                     SELECT max(since) FROM planning_category WHERE owner = :owner AND since <= :since
                 )
                """).param("owner", owner).param("since", since).param("recordMonth", recordMonth)
                .query(rs -> {
                    var rate = new Rate(rs.getString("kind"), rs.getString("unit"), rs.getString("value"), rs.getLong("plan"));
                    var previous = new Previous(rate, rs.getBoolean("copied"), rs.getBoolean("automatic"));
                    previousRates.put(rs.getString("category"), previous);
                });
        jdbc.sql("DELETE FROM planning_category WHERE owner = ? AND since = ?").params(owner, since).update();
        for (int i = 0; i < draft.rows().size(); i++) {
            PlanDraft.Row row = draft.rows().get(i);
            String code = row.code();
            if (code.isEmpty()) {
                code = UUID.randomUUID().toString();
                // The original month table references this catalogue. Owner-specific labels live in planning_category.
                jdbc.sql("""
                        INSERT INTO category (code, name, display_order)
                        SELECT ?, ?, coalesce(max(display_order), 0) + 1 FROM category
                        """).params(code, row.name().strip()).update();
            }
            long rubles = Long.parseLong(plan.fields().get(i).amount());
            jdbc.sql("""
                    INSERT INTO planning_category (owner, since, category, name, kind, addition_order, unit, value, plan)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """).params(owner, since, code, row.name().strip(), row.group(), i + 1, row.unit(), row.value(), rubles).update();
            var previous = previousRates.get(code);
            var rate = new Rate(row.group(), row.unit(), row.value(), rubles);
            boolean sameRate = previous != null && rate.equals(previous.rate());
            boolean rolloverCopy = overrides.contains(code) || (sameRate && previous.copied());
            // A label or another category's edit does not turn this calculated rate into a manual rate.
            boolean automatic = write == Write.ROLLOVER
                    || (previous != null && previous.automatic() && (!recordMonth || sameRate));
            if (automatic) {
                jdbc.sql("INSERT INTO planning_automatic_category_rate VALUES (?, ?, ?)").params(owner, since, code).update();
            }
            if (rolloverCopy) {
                jdbc.sql("INSERT INTO planning_category_rollover_copy (owner, since, category) VALUES (?, ?, ?)")
                        .params(owner, since, code).update();
            }
            if (rolloverCopy || (recordMonth && automatic)) continue;
            if (recordMonth) {
                int added = jdbc.sql("""
                        INSERT INTO category_month (owner, period, category, plan, actual) VALUES (?, ?, ?, ?, 0)
                        ON CONFLICT(owner, period, category) DO NOTHING
                        """).params(owner, since, code, rubles).update();
                if (added == 1) {
                    jdbc.sql("""
                            INSERT INTO category_month_inherited_plan (owner, period, category) VALUES (?, ?, ?)
                            """).params(owner, since, code).update();
                }
            }
            if (write != Write.ROLLOVER) {
                // An explicit rate supersedes the calculated setting for inherited rows that follow it.
                jdbc.sql("""
                        UPDATE category_month SET plan = ?
                         WHERE owner = ? AND period >= ? AND category = ? AND plan <> ?
                           AND EXISTS (SELECT 1 FROM category_month_inherited_plan i
                                        WHERE i.owner = category_month.owner AND i.period = category_month.period
                                          AND i.category = category_month.category)
                           AND NOT EXISTS (
                               SELECT 1 FROM category_month m
                                WHERE m.owner = category_month.owner AND m.category = category_month.category
                                  AND m.period BETWEEN ? AND category_month.period
                                  AND NOT EXISTS (SELECT 1 FROM category_month_inherited_plan i
                                                   WHERE i.owner = m.owner AND i.period = m.period
                                                     AND i.category = m.category)
                           )
                        """).params(rubles, owner, since, code, rubles, since).update();
            }
        }
    }
}
