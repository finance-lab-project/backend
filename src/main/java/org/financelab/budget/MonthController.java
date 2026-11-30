package org.financelab.budget;

import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.security.Principal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
class MonthController {
    private final MonthStore store;
    private final BudgetPeriod period;
    private final CurrencyBalances currencies;

    MonthController(MonthStore store, BudgetPeriod period, CurrencyBalances currencies) {
        this.store = store;
        this.period = period;
        this.currencies = currencies;
    }

    @GetMapping("/")
    String home(Principal owner) {
        return owner == null ? "landing" : "redirect:/months/" + period.current();
    }

    @GetMapping("/privacy")
    String privacy(Model model) {
        model.addAttribute("privacyVersion", RegisteredAccounts.PRIVACY_NOTICE);
        return "privacy";
    }

    @GetMapping("/months")
    String select(@RequestParam int year, @RequestParam int month) {
        if (year < 1 || year > 9999 || month < 1 || month > 12) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, InterfaceLanguage.text("ui.enter-a-month-and-year"));
        }
        return "redirect:/months/" + YearMonth.of(year, month);
    }

    @GetMapping("/months/{month}")
    String month(Principal principal, @PathVariable @DateTimeFormat(pattern = "uuuu-MM") YearMonth month,
                 @RequestParam(defaultValue = "false") boolean edit, Model model) {
        String owner = PilotIdentity.ownerId(principal);
        return view(model, owner, month, store.read(owner, month), edit);
    }

    @PostMapping("/months/{month}/reconcile")
    String reconcile(Principal principal, @PathVariable @DateTimeFormat(pattern = "uuuu-MM") YearMonth month,
                     @RequestParam Map<String, String> fields, Model model, HttpServletResponse response) {
        String owner = PilotIdentity.ownerId(principal);
        var errors = new HashMap<String, String>();
        long balance = Rubles.parseField("cardBalance", fields, errors);
        LocalDate date = null;
        try {
            date = LocalDate.parse(fields.getOrDefault("referenceDate", ""));
            if (date.getYear() < 1 || !month.equals(YearMonth.from(date)) || date.isAfter(period.todayInMoscow())) {
                errors.put("referenceDate", InterfaceLanguage.text("validation.reconciliation-date-range"));
            }
        } catch (DateTimeParseException invalid) {
            errors.put("referenceDate", InterfaceLanguage.text("ui.enter-a-reconciliation-date"));
        }
        if (!errors.isEmpty()) {
            response.setStatus(HttpStatus.UNPROCESSABLE_CONTENT.value());
            model.addAttribute("reconciliationErrors", errors);
            model.addAttribute("reconciliationDraft", fields);
            return view(model, owner, month, store.read(owner, month), false);
        }
        store.reconcile(owner, date, balance);
        return "redirect:/months/" + month;
    }

    @PostMapping("/months/linked-value")
    ResponseEntity<String> linkedValue(@RequestParam String unit, @RequestParam String value,
                                       @RequestParam String planningIncome) {
        long income;
        try {
            income = Long.parseLong(planningIncome);
        } catch (NumberFormatException invalid) {
            return ResponseEntity.badRequest().body(InterfaceLanguage.text("validation.planning-income"));
        }
        try {
            String linked = switch (unit) {
                case "amount" -> PlanCalculator.displayedPercent(Rubles.parse(value), income);
                case "percent" -> Rubles.number(MonthActuals.fromPercent(value, income));
                default -> throw new IllegalArgumentException(InterfaceLanguage.text("ui.select-rubles-or-percent"));
            };
            return ResponseEntity.ok(linked);
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.unprocessableContent().body(invalid.getMessage());
        }
    }

    @PostMapping("/months/{month}")
    String save(Principal principal, @PathVariable @DateTimeFormat(pattern = "uuuu-MM") YearMonth month,
                @RequestParam long revision, @RequestParam long planRevision, @RequestParam Map<String, String> fields,
                Model model, HttpServletResponse response, RedirectAttributes redirect) {
        String owner = PilotIdentity.ownerId(principal);
        MonthBudget current = store.read(owner, month);
        var draft = new HashMap<>(fields);
        var errors = new HashMap<String, String>();
        if (revision == current.figures().revision() && planRevision == current.planRevision()) {
            MonthActuals actuals = MonthActuals.parse(current, draft, errors);
            var keys = MonthActuals.savedFields(current).keySet().stream().filter(key -> !key.startsWith("percent-")).toList();
            var foreign = currencies.parseBudget(owner, month, draft, keys, errors);
            var correction = MonthActuals.correctionDate(month, store.reconciliationDate(owner), draft, errors);
            if (!errors.isEmpty()) {
                response.setStatus(HttpStatus.UNPROCESSABLE_CONTENT.value());
                model.addAttribute("revision", revision);
                model.addAttribute("draft", draft);
                model.addAttribute("errors", errors);
                return view(model, owner, month, current, true);
            }
            if (store.replace(owner, month, current, revision, actuals, correction, foreign)) {
                redirect.addFlashAttribute("saved", true);
                return "redirect:/months/" + month;
            }
            current = store.read(owner, month);
        }

        // Keep the submitted inputs for review and include any categories added on the other device.
        MonthActuals.savedFields(current).forEach(draft::putIfAbsent);
        CurrencyBalances.inputs(currencies.budget(owner, month)).forEach(draft::putIfAbsent);
        MonthActuals.parse(current, draft, errors);
        // An invalid typed value still needs correction before the owner can accept the new revision.
        if (errors.keySet().stream().anyMatch(key -> !fields.getOrDefault(key, "").isBlank())) {
            model.addAttribute("revision", revision);
        }
        response.setStatus(HttpStatus.CONFLICT.value());
        model.addAttribute("conflict", true);
        model.addAttribute("draft", draft);
        model.addAttribute("errors", errors);
        return view(model, owner, month, current, true);
    }

    private String view(Model model, String owner, YearMonth month, MonthBudget budget, boolean editing) {
        var cash = store.cash(owner, month);
        model.addAttribute("cash", cash);
        var today = period.todayInMoscow();
        if (!month.isAfter(YearMonth.from(today))) {
            model.addAttribute("reconciliationMax", month.equals(YearMonth.from(today)) ? today : month.atEndOfMonth());
            var defaults = cash != null && month.equals(YearMonth.from(cash.date()))
                    ? Map.of("referenceDate", cash.date().toString(), "cardBalance", Rubles.number(cash.cardBalance()))
                    : Map.of();
            model.mergeAttributes(Map.of("reconciliationDraft", defaults, "reconciliationErrors", Map.of()));
        }
        model.addAttribute("editing", editing);
        var foreign = currencies.budget(owner, month);
        var totals = new HashMap<String, CurrencyBalances.Valuation>();
        totals.put("income", currencies.budgetTotal(month, budget.figures().income(), foreign.getOrDefault("income", List.of())));
        totals.put("contributions", currencies.budgetTotal(month, budget.figures().contributions(), foreign.getOrDefault("contributions", List.of())));
        totals.put("spending", currencies.budgetTotal(month, budget.totalSpending(), CurrencyBalances.spending(foreign)));
        var prior = currencies.spendingBefore(owner, month.isBefore(period.current()) ? month : period.current());
        var buffers = new HashMap<String, BigDecimal>();
        var remaining = new HashMap<String, BigDecimal>();
        var available = new HashMap<String, BigDecimal>();
        for (var row : budget.categories()) {
            String key = "amount-" + row.code();
            var actual = currencies.budgetTotal(month, row.actual(), foreign.getOrDefault(key, List.of()));
            var priorActual = currencies.budgetTotal(month, 0, prior.getOrDefault(key, List.of()));
            var buffer = CurrencyBalances.subtract(row.buffer(), priorActual);
            var remainder = CurrencyBalances.subtract(row.plan(), actual);
            totals.put(key, actual);
            buffers.put(row.code(), buffer);
            remaining.put(row.code(), remainder);
            available.put(row.code(), buffer == null || remainder == null ? null : buffer.add(remainder));
        }
        model.addAttribute("currencyBuffers", buffers);
        model.addAttribute("currencyRemaining", remaining);
        model.addAttribute("currencyAvailable", available);
        model.addAttribute("monthRemaining", CurrencyBalances.subtract(budget.totalPlan(), totals.get("spending")));
        model.addAttribute("currencyTotals", totals);
        model.addAttribute("foreign", foreign);
        model.addAttribute("valuationDate", currencies.valuationDate(month));
        if (editing) {
            model.addAttribute("cashReferenceDate", store.reconciliationDate(owner));
            var original = MonthActuals.savedFields(budget);
            original.putAll(CurrencyBalances.inputs(foreign));
            if (model.getAttribute("draft") instanceof Map<?, ?> draft) {
                // Older clients may omit the currency fields.
                @SuppressWarnings("unchecked")
                var submitted = (Map<String, String>) draft;
                CurrencyBalances.inputs(foreign).forEach(submitted::putIfAbsent);
            }
            model.addAttribute("original", original);
            model.mergeAttributes(Map.of("draft", original, "errors", Map.of(), "revision", budget.figures().revision()));
        }
        model.addAttribute("month", budget);
        model.addAttribute("period", month);
        YearMonth current = period.currentInMoscow();
        model.addAttribute("historyPeriod", month.isBefore(current) ? month : current.minusMonths(1));
        model.addAttribute("months", BudgetPeriod.months());
        model.addAttribute("title", BudgetPeriod.title(month));
        if (budget.terms() != null) model.addAttribute("allocation", budget.allocation());
        return "month";
    }
}
