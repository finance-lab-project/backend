package org.financelab.budget;

import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.security.Principal;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.financelab.budget.InvestmentStore.AccountKind;
import org.financelab.budget.InvestmentStore.AccountMonth;
import org.financelab.budget.InvestmentStore.Figures;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
@RequestMapping("/investments")
class InvestmentController {
    private final InvestmentStore store;
    private final BudgetPeriod period;
    private final MonthStore budget;
    private final CurrencyBalances currencies;
    private final InvestmentOverview overview;

    InvestmentController(InvestmentStore store, BudgetPeriod period, MonthStore budget, CurrencyBalances currencies,
                         InvestmentOverview overview) {
        this.store = store;
        this.period = period;
        this.budget = budget;
        this.currencies = currencies;
        this.overview = overview;
    }

    @GetMapping
    String select(@RequestParam(required = false) Integer year, @RequestParam(required = false) Integer month) {
        if (year == null && month == null) return "redirect:/investments/" + period.current();
        if (year == null || month == null || month < 1 || month > 12) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, InterfaceLanguage.text("ui.enter-a-month-and-year"));
        }
        requireValidYear(year);
        return "redirect:/investments/" + YearMonth.of(year, month);
    }

    @GetMapping("/{month}")
    String investments(Principal principal, @PathVariable @DateTimeFormat(pattern = "uuuu-MM") YearMonth month,
                       Model model) {
        String owner = PilotIdentity.ownerId(principal);
        requireValidYear(month.getYear());
        return view(model, owner, month, store.read(owner, month));
    }

    @GetMapping("/{month}/overview")
    String overview(Principal principal, @PathVariable @DateTimeFormat(pattern = "uuuu-MM") YearMonth month,
                    Model model, HttpServletResponse response) {
        requireValidYear(month.getYear());
        response.setHeader("Cache-Control", "no-store");
        model.addAttribute("snapshot", overview.forMonth(PilotIdentity.ownerId(principal), null, month));
        return "investment-overview :: content";
    }

    @PostMapping("/{month}/accounts")
    String addAccount(Principal principal, @PathVariable @DateTimeFormat(pattern = "uuuu-MM") YearMonth month,
                      @RequestParam(defaultValue = "") String name,
                      @RequestParam(defaultValue = "INVESTMENT") AccountKind kind,
                      Model model, HttpServletResponse response,
                      RedirectAttributes redirect) {
        String owner = PilotIdentity.ownerId(principal);
        requireValidYear(month.getYear());
        String accountName = name.strip();
        String error = null;
        if (accountName.isEmpty()) {
            error = InterfaceLanguage.text("ui.enter-an-account-name");
        } else if (!store.addAccount(owner, accountName, kind)) {
            error = InterfaceLanguage.text("ui.an-account-with-this-name");
        }
        if (error != null) {
            response.setStatus(HttpStatus.UNPROCESSABLE_CONTENT.value());
            model.addAttribute("nameError", error);
            model.addAttribute("accountName", accountName);
            model.addAttribute("selectedKind", kind);
            return view(model, owner, month, store.read(owner, month));
        }
        redirect.addFlashAttribute("accountAdded", true);
        return "redirect:/investments/" + month;
    }

    @PostMapping("/{month}/accounts/{accountId}")
    String saveMonth(Principal principal, @PathVariable @DateTimeFormat(pattern = "uuuu-MM") YearMonth month,
                     @PathVariable long accountId, @RequestParam Map<String, String> fields,
                     Model model, HttpServletResponse response, RedirectAttributes redirect) {
        String owner = PilotIdentity.ownerId(principal);
        requireValidYear(month.getYear());
        var errors = new HashMap<String, String>();
        long closingValue = 0;
        var accounts = store.read(owner, month);
        if (accounts.stream().noneMatch(account -> account.id() == accountId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        var saved = currencies.closing(accountId, month);
        var closingDate = currencies.closingDate(month, saved);
        var closingParts = currencies.parse(fields, "closingValue", closingDate, saved.parts(), errors);
        if (month.equals(period.currentInMoscow())) {
            closingParts = currencies.currentParts(closingParts, closingDate);
        }
        if (!fields.getOrDefault("closingValue", "").isBlank() || closingParts.isEmpty()) {
            closingValue = Rubles.parseField("closingValue", fields, errors);
        }
        long creditedIncome = Rubles.parseField("creditedIncome", fields, errors);
        if (!errors.isEmpty()) {
            response.setStatus(HttpStatus.UNPROCESSABLE_CONTENT.value());
            model.addAttribute("draftAccount", accountId);
            model.addAttribute("draft", fields);
            model.addAttribute("errors", errors);
            return view(model, owner, month, accounts);
        }
        if (!store.saveMonth(owner, accountId, month, new Figures(closingValue, creditedIncome), closingDate, closingParts)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        redirect.addFlashAttribute("savedAccount", accountId);
        return "redirect:/investments/" + month + "#account-" + accountId;
    }

    private String view(Model model, String owner, YearMonth month, List<AccountMonth> accounts) {
        model.addAttribute("period", month);
        model.addAttribute("months", BudgetPeriod.months());
        model.addAttribute("title", BudgetPeriod.title(month));
        model.addAttribute("accounts", accounts);
        model.addAttribute("accountKinds", AccountKind.values());
        model.addAttribute("previousTitle", BudgetPeriod.title(month.minusMonths(1)));
        boolean complete = !accounts.isEmpty() && accounts.stream().allMatch(account -> account.value() != null);
        boolean previousComplete = !accounts.isEmpty() && accounts.stream().allMatch(account -> account.previousValue() != null);
        var values = new LinkedHashMap<Long, CurrencyBalances.AccountValues>();
        var marketDate = currencies.valuationDate(month);
        var closingInputs = new HashMap<Long, Map<String, String>>();
        for (var account : accounts) {
            var parts = currencies.closing(account.id(), month);
            values.put(account.id(), currencies.account(owner, account.id(), month, account.value(), parts,
                    account.openingDate(), marketDate));
            closingInputs.put(account.id(), CurrencyBalances.inputs(Map.of("closingValue", parts.parts())));
        }
        model.addAttribute("accountValues", values);
        model.addAttribute("closingInputs", closingInputs);
        model.addAttribute("emptyErrors", Map.of());
        List<BigDecimal> closings = values.values().stream().map(value -> value.closing().total()).toList();
        BigDecimal value = complete ? sumComplete(closings) : null;
        YearMonth prior = month.minusMonths(1);
        BigDecimal previous = previousComplete ? sumComplete(accounts.stream().map(account -> currencies.closingValue(
                prior, account.previousValue(), currencies.closing(account.id(), prior)).total()).toList()) : null;
        model.addAttribute("valuationDate", marketDate);
        model.addAttribute("portfolioValue", value);
        model.addAttribute("marketPortfolioValue", sumComplete(values.values().stream().map(item -> item.market().total()).toList()));
        model.addAttribute("previousValue", previous);
        model.addAttribute("valueChange", value != null && previous != null ? value.subtract(previous) : null);
        model.addAttribute("missingIncomeRate", accounts.stream().anyMatch(AccountMonth::missingIncomeRate));
        model.addAttribute("portfolioIncome", !accounts.isEmpty() && accounts.stream().allMatch(account -> account.income() != null)
                ? accounts.stream().map(AccountMonth::income).reduce(BigDecimal.ZERO, BigDecimal::add) : null);
        var contributions = budget.savedFigures(owner, month)
                .filter(MonthBudget.Figures::contributionsRecorded)
                .map(MonthBudget.Figures::contributions);
        var parts = currencies.budget(owner, month).getOrDefault("contributions", List.of());
        if (contributions.isPresent() || !parts.isEmpty()) {
            model.addAttribute("budgetContributions", currencies.budgetTotal(month, contributions.orElse(0L), parts));
        }
        return "investments";
    }

    static BigDecimal sumComplete(List<BigDecimal> amounts) {
        return amounts.isEmpty() || amounts.stream().anyMatch(Objects::isNull)
                ? null : amounts.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static void requireValidYear(int year) {
        if (year < 1 || year > 9999) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, InterfaceLanguage.text("ui.enter-a-year-from-1"));
        }
    }
}
