package org.financelab.budget;

import java.math.BigDecimal;
import java.security.Principal;
import java.time.YearMonth;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class BudgetCategoriesApi {
    private final MonthStore months;
    private final PlanStore plans;
    private final CurrencyBalances currencies;
    private final BudgetPeriod period;

    BudgetCategoriesApi(MonthStore months, PlanStore plans, CurrencyBalances currencies, BudgetPeriod period) {
        this.months = months;
        this.plans = plans;
        this.currencies = currencies;
        this.period = period;
    }

    record Category(String code, String name, String planned, String spent, String monthlyRemainder,
                    String incomingCarryover, String available) {}
    record Categories(String period, String currency, List<Category> categories) {}

    @GetMapping("/api/v1/budget/categories")
    @Transactional(readOnly = true)
    public ResponseEntity<Categories> categories(Principal principal,
            @RequestParam(required = false) @DateTimeFormat(pattern = "uuuu-MM") YearMonth month) {
        YearMonth current = period.currentInMoscow();
        YearMonth selected = month == null ? current : month;
        if (selected.getYear() < 1 || selected.getYear() > 9999) return ResponseEntity.badRequest().build();
        String owner = PilotIdentity.ownerId(principal);
        YearMonth cutoff = selected.isBefore(current) ? selected : current;
        var balances = months.openingBalances(owner, cutoff);
        var priorCurrency = currencies.spendingBefore(owner, cutoff);
        var currentCurrency = currencies.budget(owner, selected);
        var projected = plans.projectedJanuaryRates(owner, selected, current);
        String january = current.withMonth(1).toString();
        var rows = months.categoryRows(owner, selected, current, plans.terms(owner, selected)).query((rs, index) -> {
            String code = rs.getString("category");
            String field = "amount-" + code;
            String effective = rs.getString("effective_period");
            long plan = rs.getLong("plan");
            if (effective == null || effective.compareTo(january) < 0) plan = projected.getOrDefault(code, plan);

            var parts = currentCurrency.getOrDefault(field, List.of());
            var spent = rs.getBoolean("actual_recorded") || !parts.isEmpty()
                    ? currencies.budgetTotal(selected, rs.getLong("actual"), parts).total() : null;
            var planned = BigDecimal.valueOf(plan);
            var remainder = spent == null ? null : planned.subtract(spent);
            var base = balances.get(code);
            var opening = base == null || !base.allActualsRecorded() ? null : CurrencyBalances.subtract(base.rubles(), currencies.budgetTotal(selected, 0,
                    priorCurrency.getOrDefault(field, List.of())));
            var available = remainder == null || opening == null ? null : opening.add(remainder);
            return new Category(code, rs.getString("name"), money(planned), money(spent), money(remainder),
                    money(opening), money(available));
        }).list();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Categories(selected.toString(), "RUB", rows));
    }

    private static String money(BigDecimal amount) {
        return amount == null ? null : amount.setScale(2).toPlainString();
    }
}
