package org.financelab.budget;

import jakarta.servlet.http.HttpServletResponse;
import java.security.Principal;
import java.time.LocalDate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

@Controller
@RequestMapping("/fire/allocation")
class CapitalAllocationController {
    private final CapitalAllocation allocation;
    private final FireStore store;
    private final ExposureMappings mappings;
    private final BudgetPeriod period;

    CapitalAllocationController(CapitalAllocation allocation, FireStore store, ExposureMappings mappings, BudgetPeriod period) {
        this.allocation = allocation;
        this.store = store;
        this.mappings = mappings;
        this.period = period;
    }

    @GetMapping
    String show(Principal principal, @RequestParam(required = false) LocalDate date, Model model) {
        report(PilotIdentity.ownerId(principal), date == null ? period.todayInMoscow() : date, model);
        return "fire-allocation";
    }

    private CapitalAllocation.Report report(String owner, LocalDate date, Model model) {
        if (date.isAfter(period.todayInMoscow()) || date.getYear() < 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var selected = store.accounts(owner).stream().filter(FireStore.Account::selected).toList();
        model.addAttribute("selected", selected);
        model.addAttribute("date", date);
        model.addAttribute("today", period.todayInMoscow());
        var report = allocation.at(owner, selected, date);
        model.addAttribute("report", report);
        return report;
    }

    @PostMapping
    String save(Principal principal, @RequestParam LocalDate date, @RequestParam LocalDate effective,
                @RequestParam String instrument, @RequestParam String source,
                @RequestParam(defaultValue = "") String classes, @RequestParam(defaultValue = "") String currencies,
                @RequestParam String factors, Model model, HttpServletResponse response) {
        String owner = PilotIdentity.ownerId(principal);
        var report = report(owner, date, model);
        // The rendered form submits the dated report's canonical identifier.
        String key = MoexQuotes.holdingKey(instrument.strip());
        var holding = report.holdings().stream().filter(h -> !h.cash() && h.identifier().equals(key))
                .findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        try {
            if (effective.isAfter(date) || effective.getYear() < 1) {
                throw new IllegalArgumentException();
            }
            mappings.save(owner, new ExposureMappings.Mapping(key, effective, source,
                    ExposureMappings.weights(classes, true), ExposureMappings.currencyWeights(currencies),
                    ExposureMappings.weights(factors, false)), holding.direct());
        } catch (IllegalArgumentException invalid) {
            response.setStatus(HttpStatus.UNPROCESSABLE_CONTENT.value());
            model.addAttribute("invalid", key);
            model.addAttribute("draft", new Draft(effective, source, classes, currencies, factors));
            return "fire-allocation";
        }
        return "redirect:/fire/allocation?date=" + date;
    }

    record Draft(LocalDate effective, String source, String classes, String currencies, String factors) {}
}
