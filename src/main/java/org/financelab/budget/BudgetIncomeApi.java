package org.financelab.budget;

import java.security.Principal;
import java.time.YearMonth;
import java.util.List;
import java.util.Locale;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class BudgetIncomeApi {
    private final MonthStore months;
    private final CurrencyBalances currencies;
    private final BudgetPeriod period;

    BudgetIncomeApi(MonthStore months, CurrencyBalances currencies, BudgetPeriod period) {
        this.months = months;
        this.currencies = currencies;
        this.period = period;
    }

    record Income(String period, String currency, boolean incomeRecorded, String actualIncome) {}

    @GetMapping("/api/v1/budget/income")
    @Transactional(readOnly = true)
    public ResponseEntity<Income> income(Principal principal, Locale locale, CsrfToken csrf,
            @RequestParam(required = false) @DateTimeFormat(pattern = "uuuu-MM") YearMonth month) {
        var selected = month == null ? period.currentInMoscow() : month;
        if (selected.getYear() < 1 || selected.getYear() > 9999) {
            return ResponseEntity.badRequest().build();
        }
        String owner = PilotIdentity.ownerId(principal);
        var figures = months.figures(owner, selected);
        var foreign = currencies.budget(owner, selected).getOrDefault("income", List.of());
        var amount = currencies.budgetTotal(selected, figures.income(), foreign).total();
        boolean recorded = figures.incomeRecorded() || !foreign.isEmpty();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header(csrf.getHeaderName(), csrf.getToken())
                .header("X-Budget-History-Period", period.historyPeriod(selected).toString())
                .header("Content-Language", locale.getLanguage()).body(new Income(
                selected.toString(), "RUB", recorded, recorded && amount != null ? amount.toPlainString() : null));
    }
}
