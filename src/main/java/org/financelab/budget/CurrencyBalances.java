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
    private final InvestmentLedger ledger;
    private final MarketValuations markets;

    record Valuation(LocalDate date, List<ExchangeRates.Part> parts, BigDecimal total, String missing) {}
    record AccountValues(Valuation closing, Valuation market, boolean openingBalance) {}
    record ClosingSnapshot(LocalDate date, List<ExchangeRates.Part> parts) {}
    private record DatedPart(LocalDate date, ExchangeRates.Part part) {}

    CurrencyBalances(JdbcClient jdbc, ExchangeRates rates, BudgetPeriod period,
                     InvestmentLedger ledger, MarketValuations markets) {
        this.jdbc = jdbc;
        this.rates = rates;
        this.period = period;
        this.ledger = ledger;
        this.markets = markets;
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

    ClosingSnapshot closing(long account, YearMonth month) {
        var parts = jdbc.sql("SELECT * FROM investment_closing_fx WHERE account_id = ? AND period = ? ORDER BY currency")
                .params(account, month.toString()).query((rs, index) -> new DatedPart(
                        LocalDate.parse(rs.getString("valuation_date")), part(rs))).list();
        var date = jdbc.sql("SELECT valuation_date FROM investment_closing_date WHERE account_id = ? AND period = ?")
                .params(account, month.toString()).query(String.class).optional().map(LocalDate::parse)
                .orElseGet(() -> parts.isEmpty() ? valuationDate(month) : parts.getFirst().date());
        return new ClosingSnapshot(date, parts.stream().map(DatedPart::part).toList());
    }

    LocalDate closingDate(YearMonth month, ClosingSnapshot saved) {
        return month.isBefore(period.currentInMoscow()) ? saved.date() : valuationDate(month);
    }

    Valuation closingValue(YearMonth month, Long rubles, ClosingSnapshot saved) {
        LocalDate date = closingDate(month, saved);
        var parts = month.equals(period.currentInMoscow()) ? currentParts(saved.parts(), date) : saved.parts();
        return total(date, rubles, parts, rubles == null ? InterfaceLanguage.text("fx.no-closing") : null);
    }

    List<ExchangeRates.Part> currentParts(List<ExchangeRates.Part> parts, LocalDate date) {
        return parts.stream().map(part -> new ExchangeRates.Part(
                part.currency(), part.amount(), rates.applicable(part.currency(), date))).toList();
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

    void saveClosing(long account, YearMonth month, LocalDate date, List<ExchangeRates.Part> parts) {
        jdbc.sql("""
                INSERT INTO investment_closing_date (account_id, period, valuation_date) VALUES (?, ?, ?)
                ON CONFLICT (account_id, period) DO UPDATE SET valuation_date = excluded.valuation_date
                """).params(account, month.toString(), date.toString()).update();
        jdbc.sql("DELETE FROM investment_closing_fx WHERE account_id = ? AND period = ?")
                .params(account, month.toString()).update();
        for (var part : parts) {
            bindPart(jdbc.sql("INSERT INTO investment_closing_fx VALUES (:account, :period, :valuationDate, :currency, :amount, :rate, :date, :source)"),
                    part).param("account", account).param("period", month.toString()).param("valuationDate", date.toString()).update();
        }
    }

    private static JdbcClient.StatementSpec bindPart(JdbcClient.StatementSpec sql, ExchangeRates.Part part) {
        var rate = part.rate();
        return sql.param("currency", part.currency()).param("amount", part.amount().toPlainString())
                .param("rate", rate == null ? null : rate.rublesPerUnit().toPlainString())
                .param("date", rate == null ? null : rate.effectiveDate().toString())
                .param("source", rate == null ? null : rate.source());
    }

    private static Valuation total(LocalDate date, Long rubles, List<ExchangeRates.Part> foreign, String missing) {
        var parts = new ArrayList<ExchangeRates.Part>();
        if (rubles != null) parts.add(new ExchangeRates.Part("RUB", BigDecimal.valueOf(rubles),
                new ExchangeRates.Rate(BigDecimal.ONE, date, "RUB")));
        parts.addAll(foreign);
        return summarize(date, parts, missing);
    }

    private static Valuation summarize(LocalDate date, List<ExchangeRates.Part> parts, String missing) {
        if (missing == null && parts.stream().anyMatch(part -> part.rubles() == null)) missing = InterfaceLanguage.text("fx.missing-rate");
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

    AccountValues account(String owner, long account, YearMonth month, Long rubles,
                          ClosingSnapshot saved, String openingDate, LocalDate date) {
        var closing = openingDate == null ? closingValue(month, rubles, saved)
                : total(LocalDate.parse(openingDate), rubles, List.of(), null);
        var opening = ledger.opening(owner, account).filter(value -> !value.date().isAfter(date));
        if (opening.isPresent() && opening.get().value() != 0) {
            var market = new Valuation(date, List.of(), null, InterfaceLanguage.text("fx.unknown-opening"));
            return new AccountValues(closing, market, openingDate != null);
        }
        var entries = ledger.read(owner, account);
        var original = new LinkedHashMap<String, BigDecimal>();
        var dated = entries.stream().filter(entry -> {
            var tradeDate = LocalDate.parse(entry.date());
            return !tradeDate.isAfter(date) && (opening.isEmpty() || tradeDate.isAfter(opening.get().date()));
        }).toList();
        for (var entry : dated) {
            original.merge(entry.currency(), new BigDecimal(entry.cashChange()), BigDecimal::add);
        }
        String missing = dated.isEmpty() && opening.isEmpty() ? InterfaceLanguage.text("fx.empty-ledger") : null;
        try {
            for (var position : markets.asOf(dated, date)) {
                if (position.value() == null) {
                    missing = InterfaceLanguage.text("fx.missing-quote", position.instrument());
                } else {
                    original.merge(position.currency(), new BigDecimal(position.value()), BigDecimal::add);
                }
            }
        } catch (org.springframework.web.server.ResponseStatusException unavailable) {
            missing = InterfaceLanguage.text("fx.quote-unavailable");
        }
        var market = original.entrySet().stream().filter(entry -> entry.getValue().signum() != 0)
                .map(entry -> new ExchangeRates.Part(entry.getKey(), entry.getValue(), rates.applicable(entry.getKey(), date)))
                .toList();
        return new AccountValues(closing, summarize(date, market, missing), openingDate != null);
    }

    static Map<String, String> inputs(Map<String, List<ExchangeRates.Part>> fields) {
        var inputs = new LinkedHashMap<String, String>();
        fields.forEach((field, parts) -> parts.forEach(part ->
                inputs.put(field + "-" + part.currency(), part.amount().toPlainString())));
        return inputs;
    }
}
