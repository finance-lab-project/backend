package org.financelab.budget;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
class CurrencyBalances {
    private final JdbcClient jdbc;
    private final ExchangeRates rates;
    private final BudgetPeriod period;
    record Valuation(LocalDate date, List<ExchangeRates.Part> parts, BigDecimal total, String missing) {}
    CurrencyBalances(JdbcClient jdbc, ExchangeRates rates, BudgetPeriod period) {
        this.jdbc = jdbc;
        this.rates = rates;
        this.period = period;
    }

    LocalDate valuationDate(YearMonth month) {
        LocalDate end = month.atEndOfMonth();
        LocalDate today = period.todayInMoscow();
        return end.isAfter(today) && month.equals(YearMonth.from(today)) ? today : end;
    }

    Map<String, List<ExchangeRates.Part>> budget(String owner, YearMonth month) {
        return budgetRange(owner, month, month).getOrDefault(month, Map.of());
    }

    Map<YearMonth, Map<String, List<ExchangeRates.Part>>> budgetRange(String owner, YearMonth first, YearMonth last) {
        var months = new LinkedHashMap<YearMonth, Map<String, List<ExchangeRates.Part>>>();
        jdbc.sql("""
                SELECT * FROM budget_actual_fx WHERE owner = ? AND period BETWEEN ? AND ?
                ORDER BY period, field, currency
                """).params(owner, first.toString(), last.toString()).query((rs, index) -> {
                    months.computeIfAbsent(YearMonth.parse(rs.getString("period")), key -> new LinkedHashMap<>())
                            .computeIfAbsent(rs.getString("field"), key -> new ArrayList<>()).add(part(rs));
                    return index;
                }).list();
        return months;
    }

    Map<String, List<ExchangeRates.Part>> spendingBefore(String owner, YearMonth cutoff) {
        var spending = new LinkedHashMap<String, List<ExchangeRates.Part>>();
        jdbc.sql("""
                SELECT * FROM budget_actual_fx WHERE owner = ? AND period < ? AND field LIKE 'amount-%'
                ORDER BY period, field, currency
                """).params(owner, cutoff.toString()).query((rs, index) -> {
                    spending.computeIfAbsent(rs.getString("field"), key -> new ArrayList<>()).add(part(rs));
                    return index;
                }).list();
        return spending;
    }

    private static ExchangeRates.Part part(java.sql.ResultSet rs) throws java.sql.SQLException {
        String rate = rs.getString("rate");
        return new ExchangeRates.Part(rs.getString("currency"), new BigDecimal(rs.getString("amount")),
                rate == null ? null : new ExchangeRates.Rate(new BigDecimal(rate),
                        LocalDate.parse(rs.getString("effective_date")), rs.getString("source")));
    }

    List<ExchangeRates.Part> parse(Map<String, String> fields, String key, LocalDate date,
                                  List<ExchangeRates.Part> saved, Map<String, String> errors) {
        var parts = new ArrayList<ExchangeRates.Part>();
        for (String currency : List.of("EUR", "RUB", "USD")) {
            String name = key + "-" + currency;
            if (!fields.containsKey(name)) {
                saved.stream().filter(part -> part.currency().equals(currency)).forEach(parts::add);
                continue;
            }
            String input = fields.get(name);
            if (input.isBlank()) continue;
            try {
                BigDecimal amount = ExchangeRates.amount(input);
                var previous = saved.stream().filter(part -> part.currency().equals(currency)
                        && part.amount().compareTo(amount) == 0).findFirst();
                parts.add(previous.orElseGet(() -> new ExchangeRates.Part(currency, amount, rates.applicable(currency, date))));
            } catch (IllegalArgumentException invalid) {
                errors.put(name, invalid.getMessage());
            }
        }
        return parts;
    }

    Map<String, List<ExchangeRates.Part>> parseBudget(String owner, YearMonth month, Map<String, String> fields,
                                                     Iterable<String> keys, Map<String, String> errors) {
        var saved = budget(owner, month);
        var result = new LinkedHashMap<>(saved);
        for (String key : keys) {
            var parts = parse(fields, key, valuationDate(month), saved.getOrDefault(key, List.of()), errors);
            if (parts.isEmpty()) result.remove(key);
            else result.put(key, parts);
        }
        return result;
    }

    Valuation budgetTotal(YearMonth month, Number base, List<ExchangeRates.Part> parts) {
        return budgetTotal(valuationDate(month), base, parts);
    }

    static Valuation budgetTotal(LocalDate date, Number base, List<ExchangeRates.Part> parts) {
        var combined = new ArrayList<ExchangeRates.Part>();
        combined.add(new ExchangeRates.Part("RUB", base == null ? BigDecimal.ZERO : new BigDecimal(base.toString()),
                new ExchangeRates.Rate(BigDecimal.ONE, date, "RUB")));
        combined.addAll(parts);
        var originals = new LinkedHashMap<String, ExchangeRates.Part>();
        for (var part : combined) {
            originals.merge(part.currency(), part, (first, second) -> new ExchangeRates.Part(first.currency(),
                    first.amount().add(second.amount()), java.util.Objects.equals(first.rate(), second.rate())
                            ? first.rate() : null));
        }
        var valuation = summarize(date, combined, null);
        return new Valuation(date, List.copyOf(originals.values()), valuation.total(), valuation.missing());
    }

    static BigDecimal subtract(Number base, Valuation actual) {
        return actual.total() == null ? null : new BigDecimal(base.toString()).subtract(actual.total());
    }

    static List<ExchangeRates.Part> spending(Map<String, List<ExchangeRates.Part>> fields) {
        return fields.entrySet().stream().filter(entry -> entry.getKey().startsWith("amount-"))
                .flatMap(entry -> entry.getValue().stream()).toList();
    }

    void saveBudget(String owner, YearMonth month, Map<String, List<ExchangeRates.Part>> fields) {
        jdbc.sql("DELETE FROM budget_actual_fx WHERE owner = ? AND period = ?")
                .params(owner, month.toString()).update();
        fields.forEach((field, parts) -> {
            for (var part : parts) {
                bindPart(jdbc.sql("INSERT INTO budget_actual_fx VALUES (:owner, :period, :field, :currency, :amount, :rate, :date, :source)"),
                        part).param("owner", owner).param("period", month.toString()).param("field", field).update();
            }
        });
    }

    private static JdbcClient.StatementSpec bindPart(JdbcClient.StatementSpec sql, ExchangeRates.Part part) {
        var rate = part.rate();
        return sql.param("currency", part.currency()).param("amount", part.amount().toPlainString())
                .param("rate", rate == null ? null : rate.rublesPerUnit().toPlainString())
                .param("date", rate == null ? null : rate.effectiveDate().toString())
                .param("source", rate == null ? null : rate.source());
    }

    private static Valuation summarize(LocalDate date, List<ExchangeRates.Part> parts, String missing) {
        if (missing == null && parts.stream().anyMatch(part -> part.rubles() == null)) missing = "Нет курса валюты";
        BigDecimal total = missing == null
                ? ExchangeRates.money(parts.stream().map(ExchangeRates.Part::rubles).reduce(BigDecimal.ZERO, BigDecimal::add))
                : null;
        return new Valuation(date, parts, total, missing);
    }

    Map<String, BigDecimal> historyRates(YearMonth month, Map<String, List<ExchangeRates.Part>> fields) {
        var result = new LinkedHashMap<String, BigDecimal>();
        for (String currency : List.of("RUB", "USD", "EUR")) {
            var rate = rates.applicable(currency, valuationDate(month));
            if (rate != null) result.put(currency, rate.rublesPerUnit());
        }
        fields.forEach((key, parts) -> parts.forEach(part -> {
            if (part.rate() != null) result.put(key + "-" + part.currency(), part.rate().rublesPerUnit());
        }));
        return result;
    }

    static Map<String, String> inputs(Map<String, List<ExchangeRates.Part>> fields) {
        var inputs = new LinkedHashMap<String, String>();
        fields.forEach((field, parts) -> parts.forEach(part ->
                inputs.put(field + "-" + part.currency(), part.amount().toPlainString())));
        return inputs;
    }
}
