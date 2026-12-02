package org.financelab.budget;

import java.util.List;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

/** Serves an immutable synthetic dataset independently of the owner database. */
@Controller
class GuestDemoController {
    public record Category(String nameKey, long planned, long spent) {}
    public record Account(String nameKey, long balance, long income) {}

    private static final List<Category> CATEGORIES = List.of(
            new Category("guest.housing", 30_000, 29_000),
            new Category("guest.groceries", 18_000, 16_500),
            new Category("guest.transport", 8_000, 7_200));
    private static final List<Account> ACCOUNTS = List.of(
            new Account("guest.brokerage", 780_000, 2_400),
            new Account("guest.deposit", 420_000, 4_100));
    private static final long CAPITAL_GOAL = 6_000_000;

    @GetMapping("/guide")
    String guide() {
        return "guide";
    }

    @GetMapping("/project")
    String project() {
        return "project";
    }

    @GetMapping("/demo")
    String demo(Model model) {
        long capital = ACCOUNTS.stream().mapToLong(Account::balance).sum();
        model.addAttribute("categories", CATEGORIES);
        model.addAttribute("income", 95_000);
        model.addAttribute("spending", CATEGORIES.stream().mapToLong(Category::spent).sum());
        model.addAttribute("contributions", 20_000);
        model.addAttribute("accounts", ACCOUNTS);
        model.addAttribute("capital", capital);
        model.addAttribute("investmentIncome", ACCOUNTS.stream().mapToLong(Account::income).sum());
        model.addAttribute("capitalGoal", CAPITAL_GOAL);
        model.addAttribute("progress", capital * 100 / CAPITAL_GOAL);
        model.addAttribute("remaining", Math.max(0, CAPITAL_GOAL - capital));
        return "guest-demo";
    }
}
