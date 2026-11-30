package org.financelab.budget;

import jakarta.servlet.http.HttpServletResponse;
import java.math.BigInteger;
import java.security.Principal;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToLongFunction;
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

    InvestmentController(InvestmentStore store, BudgetPeriod period, MonthStore budget) {
        this.store = store;
        this.period = period;
        this.budget = budget;
    }

    @GetMapping
    String select(@RequestParam(required = false) Integer year, @RequestParam(required = false) Integer month) {
        if (year == null && month == null) return "redirect:/investments/" + period.current();
        if (year == null || month == null || month < 1 || month > 12) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Укажите месяц и год.");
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
            error = "Введите название счёта.";
        } else if (!store.addAccount(owner, accountName, kind)) {
            error = "Счёт с таким названием уже есть.";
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
        long closingValue = Rubles.parseField("closingValue", fields, errors);
        long creditedIncome = Rubles.parseField("creditedIncome", fields, errors);
        if (!errors.isEmpty()) {
            var accounts = store.read(owner, month);
            if (accounts.stream().noneMatch(account -> account.id() == accountId)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            }
            response.setStatus(HttpStatus.UNPROCESSABLE_CONTENT.value());
            model.addAttribute("draftAccount", accountId);
            model.addAttribute("draft", fields);
            model.addAttribute("errors", errors);
            return view(model, owner, month, accounts);
        }
        if (!store.saveMonth(owner, accountId, month, new Figures(closingValue, creditedIncome))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        redirect.addFlashAttribute("savedAccount", accountId);
        return "redirect:/investments/" + month + "#account-" + accountId;
    }

    private String view(Model model, String owner, YearMonth month, List<AccountMonth> accounts) {
        model.addAttribute("period", month);
        model.addAttribute("months", BudgetPeriod.MONTHS);
        model.addAttribute("title", BudgetPeriod.title(month));
        model.addAttribute("accounts", accounts);
        model.addAttribute("accountKinds", AccountKind.values());
        model.addAttribute("previousTitle", BudgetPeriod.title(month.minusMonths(1)));
        boolean complete = !accounts.isEmpty() && accounts.stream().allMatch(account -> account.value() != null);
        boolean previousComplete = !accounts.isEmpty() && accounts.stream().allMatch(account -> account.previousValue() != null);
        BigInteger value = complete ? total(accounts, AccountMonth::value) : null;
        BigInteger previous = previousComplete ? total(accounts, AccountMonth::previousValue) : null;
        model.addAttribute("portfolioValue", value);
        model.addAttribute("previousValue", previous);
        model.addAttribute("valueChange", complete && previousComplete ? value.subtract(previous) : null);
        model.addAttribute("portfolioIncome", !accounts.isEmpty() && accounts.stream().allMatch(account -> account.income() != null)
                ? accounts.stream().map(AccountMonth::income).reduce(BigInteger.ZERO, BigInteger::add) : null);
        model.addAttribute("contributions", budget.savedFigures(owner, month)
                .filter(MonthBudget.Figures::contributionsRecorded)
                .map(MonthBudget.Figures::contributions).orElse(null));
        return "investments";
    }

    private static BigInteger total(List<AccountMonth> accounts, ToLongFunction<AccountMonth> field) {
        return accounts.stream().mapToLong(field).mapToObj(BigInteger::valueOf).reduce(BigInteger.ZERO, BigInteger::add);
    }

    private static void requireValidYear(int year) {
        if (year < 1 || year > 9999) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Укажите год от 1 до 9999.");
        }
    }
}
