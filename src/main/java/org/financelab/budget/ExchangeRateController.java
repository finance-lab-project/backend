package org.financelab.budget;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
class ExchangeRateController {
    static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");
    private static final DateTimeFormatter RU_TIME = DateTimeFormatter.ofPattern("dd.MM.uuuu HH:mm:ss").withZone(MOSCOW);
    private static final DateTimeFormatter EN_TIME = DateTimeFormatter.ofPattern("MMMM d, uuuu HH:mm:ss", java.util.Locale.ENGLISH).withZone(MOSCOW);
    private final ExchangeRates rates;
    private final BudgetPeriod period;

    ExchangeRateController(ExchangeRates rates, BudgetPeriod period) {
        this.rates = rates;
        this.period = period;
    }

    @GetMapping("/exchange-rates")
    String show(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date, Model model) {
        LocalDate requested = date == null ? period.todayInMoscow() : date;
        model.addAttribute("period", period.current());
        model.addAttribute("date", requested);
        model.addAttribute("source", rates.source());
        model.addAttribute("usd", rates.applicable("USD", requested));
        model.addAttribute("eur", rates.applicable("EUR", requested));
        var success = rates.lastSuccess();
        if (success != null) {
            model.addAttribute("success", success);
            var formatter = java.util.Locale.ENGLISH.equals(InterfaceLanguage.current()) ? EN_TIME : RU_TIME;
            model.addAttribute("successTime", formatter.format(success.time()) + " (" + InterfaceLanguage.text("ledger.msk") + ")");
        }
        return "exchange-rates";
    }

    @PostMapping("/exchange-rates")
    String refresh(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                   @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate displayedDate,
                   RedirectAttributes redirect) {
        boolean refreshed = date.getYear() >= 1 && !date.isAfter(period.todayInMoscow()) && rates.refresh(date, Clock.systemUTC());
        redirect.addFlashAttribute("refreshMessage", refreshed ? InterfaceLanguage.text("fx.updated")
                : InterfaceLanguage.text("fx.failed", period.date(date)));
        redirect.addAttribute("date", (!refreshed && displayedDate != null ? displayedDate : date).toString());
        return "redirect:/exchange-rates";
    }
}
