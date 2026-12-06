package org.financelab.budget;

import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.security.Principal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.Currency;
import java.util.Locale;
import java.util.Map;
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

@Controller
@RequestMapping("/investments/{month}/accounts/{account}/ledger/coupons")
class BondCouponController {
    private final InvestmentLedger ledger;
    private final BondCoupons coupons;

    BondCouponController(InvestmentLedger ledger, BondCoupons coupons) {
        this.ledger = ledger;
        this.coupons = coupons;
    }

    @GetMapping
    String show(Principal principal, @PathVariable @DateTimeFormat(pattern = "uuuu-MM") YearMonth month,
                @PathVariable long account, Model model) {
        return page(PilotIdentity.ownerId(principal), month, account, model);
    }

    @PostMapping
    String save(Principal principal, @PathVariable @DateTimeFormat(pattern = "uuuu-MM") YearMonth month,
                @PathVariable long account, @RequestParam Map<String, String> fields, Model model,
                HttpServletResponse response) {
        String owner = PilotIdentity.ownerId(principal);
        try {
            var payment = LocalDate.parse(fields.getOrDefault("paymentDate", ""));
            var record = LocalDate.parse(fields.getOrDefault("recordDate", ""));
            var instrument = fields.getOrDefault("instrument", "").strip().toUpperCase(Locale.ROOT);
            var dayCount = fields.getOrDefault("dayCount", "").strip();
            String currency = Currency.getInstance(fields.getOrDefault("currency", "").strip()
                    .toUpperCase(Locale.ROOT)).getCurrencyCode();
            if (!MoexQuotes.isIsin(instrument) || dayCount.isBlank() || dayCount.length() > 80
                    || record.isAfter(payment) || !YearMonth.from(payment).equals(month)) {
                throw new IllegalArgumentException();
            }
            var units = "true".equals(fields.get("confirmEntitlement"))
                    ? ledger.couponUnits(owner, account, instrument, record).orElse(null)
                    : null;
            var row = new BondCoupons.Payment(instrument, payment, record, number(fields.get("perUnit")),
                    currency, dayCount, units);
            if (!coupons.save(owner, account, row)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        } catch (IllegalArgumentException | DateTimeParseException invalid) {
            response.setStatus(422);
            model.addAttribute("invalid", true);
            model.addAttribute("draft", fields);
            return page(owner, month, account, model);
        }
        return "redirect:" + ledgerPath(month, account) + "/coupons";
    }

    private String page(String owner, YearMonth month, long account, Model model) {
        var name = ledger.accountName(owner, account).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        model.addAttribute("accountName", name);
        model.addAttribute("ledgerPath", ledgerPath(month, account));
        model.addAttribute("month", month);
        model.addAttribute("payments", coupons.forMonth(owner, account, month));
        if (!model.containsAttribute("draft")) model.addAttribute("draft", Map.of("currency", "RUB"));
        return "bond-coupons";
    }

    private static String ledgerPath(YearMonth month, long account) {
        return "/investments/" + month + "/accounts/" + account + "/ledger";
    }

    private static BigDecimal number(String value) {
        if (value == null || !value.strip().matches("[0-9]{1,16}([.,][0-9]{1,8})?")) {
            throw new IllegalArgumentException();
        }
        return new BigDecimal(value.strip().replace(',', '.'));
    }
}
