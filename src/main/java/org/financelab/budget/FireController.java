package org.financelab.budget;

import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.Principal;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.stream.Collectors;
import org.financelab.budget.FireStore.Account;
import org.financelab.budget.FireStore.AccountIncome;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
@RequestMapping("/fire")
class FireController {
    record IncomeGap(YearMonth month, String title, List<String> accounts) {}

    private final FireStore store;
    private final BudgetPeriod period;
    private final CurrencyBalances currencies;

    FireController(FireStore store, BudgetPeriod period, CurrencyBalances currencies) {
        this.store = store;
        this.period = period;
        this.currencies = currencies;
    }

    @GetMapping
    String fire(Principal principal, Model model) {
        String owner = PilotIdentity.ownerId(principal);
        Long capitalGoal = store.goal(owner, "capital");
        var accounts = store.accounts(owner);
        var selected = accounts.stream().filter(Account::selected).toList();
        var missing = selected.stream().filter(account -> account.balance() == null).map(Account::name).toList();

        model.addAttribute("period", period.current());
        model.addAttribute("capitalGoal", capitalGoal);
        Long incomeGoal = store.goal(owner, "income");
        model.addAttribute("incomeGoal", incomeGoal);
        addIncomeProgress(owner, incomeGoal, model);
        model.addAttribute("accounts", accounts);
        model.addAttribute("openingValuations", selected.stream().filter(account -> account.openingDate() != null).toList());
        model.addAttribute("emptySelection", selected.isEmpty());
        model.addAttribute("missingAccounts", missing);
        if (!selected.isEmpty() && selected.getFirst().month() != null) {
            model.addAttribute("observationMonth", selected.getFirst().month());
            model.addAttribute("observationTitle", BudgetPeriod.title(selected.getFirst().month()));
        }
        var values = new LinkedHashMap<Long, CurrencyBalances.AccountValues>();
        YearMonth reportingMonth = selected.isEmpty() || selected.getFirst().month() == null
                ? period.currentInMoscow() : selected.getFirst().month();
        var marketDate = currencies.valuationDate(reportingMonth);
        for (var account : selected) {
            values.put(account.id(), currencies.account(owner, account.id(), reportingMonth, account.balance(),
                    currencies.closing(account.id(), reportingMonth), account.openingDate(), marketDate));
        }
        model.addAttribute("accountValues", values);
        model.addAttribute("valuationDate", marketDate);
        model.addAttribute("marketCapital", InvestmentController.sumComplete(values.values().stream()
                .map(item -> item.market().total()).toList()));
        BigDecimal capital = InvestmentController.sumComplete(values.values().stream()
                .map(item -> item.closing().total()).toList());
        if (capital != null) {
            model.addAttribute("capital", capital);
            if (capitalGoal != null) {
                BigDecimal percentage = capital.movePointRight(2)
                        .divide(BigDecimal.valueOf(capitalGoal), 2, RoundingMode.HALF_UP);
                model.addAttribute("percentage", displayPercentage(percentage));
                model.addAttribute("remaining", BigDecimal.valueOf(capitalGoal).subtract(capital).max(BigDecimal.ZERO));
            }
        }
        return "fire";
    }

    private void addIncomeProgress(String owner, Long goal, Model model) {
        YearMonth last = period.currentInMoscow().minusMonths(1);
        var history = store.incomeHistory(owner, last);
        if (history.isEmpty()) return;

        var months = history.stream().collect(Collectors.groupingBy(
                AccountIncome::month, LinkedHashMap::new, Collectors.toList()));
        var gaps = new ArrayList<IncomeGap>();
        BigDecimal credited = BigDecimal.ZERO;
        BigDecimal completeTotal = BigDecimal.ZERO;
        boolean hasPayoutData = false;
        int completeMonths = 0;
        for (var month : months.entrySet()) {
            var missing = month.getValue().stream()
                    .filter(account -> !account.complete()).map(AccountIncome::name).toList();
            BigDecimal total = month.getValue().stream().map(AccountIncome::credited)
                    .filter(amount -> amount != null).reduce(BigDecimal.ZERO, BigDecimal::add);
            credited = credited.add(total);
            hasPayoutData |= month.getValue().stream().anyMatch(account -> account.credited() != null);
            if (missing.isEmpty()) {
                completeTotal = completeTotal.add(total);
                completeMonths++;
            } else {
                gaps.add(new IncomeGap(month.getKey(), BudgetPeriod.title(month.getKey()), missing));
            }
        }

        model.addAttribute("incomeFirst", history.getFirst().month());
        model.addAttribute("incomeLast", last);
        model.addAttribute("incomeFirstTitle", BudgetPeriod.title(history.getFirst().month()));
        model.addAttribute("incomeLastTitle", BudgetPeriod.title(last));
        boolean missingRate = history.stream().anyMatch(AccountIncome::missingRate);
        model.addAttribute("missingIncomeRate", missingRate);
        if (hasPayoutData && !missingRate) model.addAttribute("incomeTotal", credited);
        model.addAttribute("incomeGaps", gaps);
        if (completeMonths == 0) return;

        BigDecimal count = BigDecimal.valueOf(completeMonths);
        model.addAttribute("incomeDuration", InterfaceLanguage.text(
                completeMonths == 1 ? "fire.income-duration-one"
                        : completeMonths <= 4 ? "fire.income-duration-few" : "fire.income-duration-many",
                Integer.toString(completeMonths)));
        model.addAttribute("incomeAverage", completeTotal.divide(count, 0, RoundingMode.HALF_UP));
        if (goal != null) {
            BigDecimal percentage = completeTotal.movePointRight(2)
                    .divide(count.multiply(BigDecimal.valueOf(goal)), 2, RoundingMode.HALF_UP);
            model.addAttribute("incomePercentage", displayPercentage(percentage));
        }
    }

    private static String displayPercentage(BigDecimal percentage) {
        return percentage.stripTrailingZeros().toPlainString().replace('.', ',');
    }

    @PostMapping("/goals/{kind:capital|income}")
    String saveGoal(Principal owner, @PathVariable String kind, @RequestParam(defaultValue = "") String amount,
                    Model model, HttpServletResponse response, RedirectAttributes redirect) {
        try {
            long goal = Rubles.parse(amount);
            if (goal <= 0) throw new IllegalArgumentException(InterfaceLanguage.text("ui.enter-an-amount-greater-than"));
            store.saveGoal(PilotIdentity.ownerId(owner), kind, goal);
        } catch (IllegalArgumentException invalid) {
            model.addAttribute(kind + "Draft", amount);
            model.addAttribute(kind + "Error", invalid.getMessage());
            response.setStatus(HttpStatus.UNPROCESSABLE_CONTENT.value());
            return fire(owner, model);
        }
        redirect.addFlashAttribute("saved", true);
        return "redirect:/fire";
    }

    @PostMapping("/accounts")
    String saveAccounts(Principal owner, @RequestParam(required = false) List<Long> accountIds,
                        Model model, HttpServletResponse response, RedirectAttributes redirect) {
        try {
            store.saveAccounts(PilotIdentity.ownerId(owner), accountIds == null ? List.of() : accountIds);
        } catch (IllegalArgumentException invalid) {
            model.addAttribute("accountsError", invalid.getMessage());
            response.setStatus(HttpStatus.UNPROCESSABLE_CONTENT.value());
            return fire(owner, model);
        }
        redirect.addFlashAttribute("saved", true);
        return "redirect:/fire";
    }
}
