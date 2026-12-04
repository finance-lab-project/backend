package org.financelab.budget;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.Principal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.time.YearMonth;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

@Controller
class YearController {
    private final MonthStore store;
    private final BudgetPeriod period;
    private final CurrencyBalances currencies;

    YearController(MonthStore store, BudgetPeriod period, CurrencyBalances currencies) {
        this.store = store;
        this.period = period;
        this.currencies = currencies;
    }

    @GetMapping("/years")
    String select(@RequestParam int year) {
        return "redirect:/years/" + validYear(year);
    }

    @GetMapping("/years/{year}")
    String year(Principal owner, @PathVariable int year, Model model) {
        YearMonth current = period.currentInMoscow();
        String ownerId = PilotIdentity.ownerId(owner);
        YearReport report = store.readYear(ownerId, validYear(year), current);
        addCurrencyReports(ownerId, report, model);
        model.addAttribute("report", report);
        model.addAttribute("months", BudgetPeriod.months());
        model.addAttribute("monthLink", year == current.getYear() ? current : YearMonth.of(year, 1));
        model.addAttribute("bufferDate", BudgetPeriod.startDate(report.cutoff()));
        model.addAttribute("averageMonths", report.averageMonths().stream()
                .map(month -> new MonthLink(month, BudgetPeriod.title(month))).toList());
        model.addAttribute("averagePeriod", BudgetPeriod.title(report.averageStart())
                + " — " + BudgetPeriod.title(report.cutoff().minusMonths(1)));
        return "year";
    }

    private void addCurrencyReports(String owner, YearReport report, Model model) {
        YearMonth first = YearMonth.of(report.year(), 1);
        YearMonth end = first.plusMonths(11);
        var all = currencies.budgetRange(owner, report.averageStart().isBefore(first) ? report.averageStart() : first, end);
        var annual = all.entrySet().stream().filter(entry -> !entry.getKey().isBefore(first))
                .map(Map.Entry::getValue).toList();
        var average = all.entrySet().stream().filter(entry -> !entry.getKey().isBefore(report.averageStart())
                        && entry.getKey().isBefore(report.cutoff())).map(Map.Entry::getValue).toList();
        var prior = currencies.spendingBefore(owner, report.cutoff());
        var total = report.totals();
        var income = currencies.budgetTotal(end, total.income(), field(annual, "income"));
        var spending = currencies.budgetTotal(end, total.spending(), spending(annual));
        var contributions = currencies.budgetTotal(end, total.contributions(), field(annual, "contributions"));
        model.addAttribute("yearIncome", income);
        model.addAttribute("yearSpending", spending);
        model.addAttribute("yearContributions", contributions);
        model.addAttribute("yearDeviation", spending.total() == null ? null
                : spending.total().subtract(new BigDecimal(report.spendingPlan())));
        model.addAttribute("yearAverages", Map.of(
                "income", average(end, report.incomeAverage(), field(average, "income")),
                "contributions", average(end, report.contributionsAverage(), field(average, "contributions")),
                "spending", average(end, report.spendingAverage(), spending(average))));
        var months = new HashMap<YearMonth, Map<String, CurrencyBalances.Valuation>>();
        for (var row : report.months()) {
            var fields = all.getOrDefault(row.period(), Map.of());
            months.put(row.period(), Map.of(
                    "income", currencies.budgetTotal(row.period(), row.actuals().income(), fields.getOrDefault("income", List.of())),
                    "contributions", currencies.budgetTotal(row.period(), row.actuals().contributions(), fields.getOrDefault("contributions", List.of())),
                    "spending", currencies.budgetTotal(row.period(), row.actuals().spending(), CurrencyBalances.spending(fields))));
        }
        model.addAttribute("currencyMonths", months);
        var actuals = new HashMap<String, CurrencyBalances.Valuation>();
        var deviations = new HashMap<String, BigDecimal>();
        var averages = new HashMap<String, CurrencyAverage>();
        var buffers = new HashMap<String, BigDecimal>();
        for (var row : report.categories()) {
            String key = "amount-" + row.code();
            var actual = currencies.budgetTotal(end, row.actual(), field(annual, key));
            actuals.put(row.code(), actual);
            deviations.put(row.code(), actual.total() == null ? null : actual.total().subtract(new BigDecimal(row.plan())));
            averages.put(row.code(), average(end, row.average(), field(average, key)));
            buffers.put(row.code(), CurrencyBalances.subtract(row.buffer(),
                    currencies.budgetTotal(end, 0, prior.getOrDefault(key, List.of()))));
        }
        model.addAttribute("currencyActuals", actuals);
        model.addAttribute("currencyDeviations", deviations);
        model.addAttribute("currencyAverages", averages);
        model.addAttribute("currencyBuffers", buffers);
        model.addAttribute("currencyBufferTotal", CurrencyBalances.subtract(report.totalBuffer(),
                currencies.budgetTotal(end, 0, CurrencyBalances.spending(prior))));
    }

    private static List<ExchangeRates.Part> field(List<Map<String, List<ExchangeRates.Part>>> months, String key) {
        return months.stream().flatMap(month -> month.getOrDefault(key, List.of()).stream()).toList();
    }

    private static List<ExchangeRates.Part> spending(List<Map<String, List<ExchangeRates.Part>>> months) {
        return months.stream().flatMap(month -> CurrencyBalances.spending(month).stream()).toList();
    }

    private CurrencyAverage average(YearMonth month, YearReport.Average original, List<ExchangeRates.Part> parts) {
        var total = currencies.budgetTotal(month, original.total(), parts).total();
        if (total == null || original.count() == 0) return new CurrencyAverage(null, original.count(), total == null);
        var amount = parts.isEmpty() ? new BigDecimal(original.rounded())
                : total.divide(BigDecimal.valueOf(original.count()), 2, RoundingMode.HALF_UP);
        return new CurrencyAverage(amount, original.count(), false);
    }

    record CurrencyAverage(BigDecimal amount, int count, boolean incomplete) {}

    public record MonthLink(YearMonth period, String title) {}

    private static int validYear(int year) {
        if (year < 1 || year > 9999) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, InterfaceLanguage.text("ui.enter-a-year-from-1"));
        }
        return year;
    }
}
