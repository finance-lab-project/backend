package org.financelab.budget;

import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.security.Principal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.financelab.budget.InvestmentLedger.Entry;
import org.financelab.budget.InvestmentLedger.Type;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.server.ResponseStatusException;

@Controller
@RequestMapping("/investments/{month}/accounts/{accountId}/ledger")
class InvestmentLedgerController {
    private final InvestmentLedger ledger;
    private final InstrumentCatalogue catalogue;
    private final MarketValuations valuations;

    InvestmentLedgerController(InvestmentLedger ledger, InstrumentCatalogue catalogue, MarketValuations valuations) {
        this.ledger = ledger;
        this.catalogue = catalogue;
        this.valuations = valuations;
    }

    @GetMapping("/instruments")
    @ResponseBody
    List<InstrumentCatalogue.Instrument> search(Principal principal,
                                                @PathVariable long accountId, @RequestParam("q") String q) {
        ledger.accountName(PilotIdentity.ownerId(principal), accountId)
                .orElseThrow(InvestmentLedgerController::notFound);
        return catalogue.search(q);
    }

    @GetMapping("/valuations")
    @ResponseBody
    List<MarketValuations.Position> valuations(Principal principal, @PathVariable long accountId,
                                              HttpServletResponse response) {
        String owner = PilotIdentity.ownerId(principal);
        ledger.accountName(owner, accountId).orElseThrow(InvestmentLedgerController::notFound);
        response.setHeader("Cache-Control", "no-store");
        return valuations.current(ledger.read(owner, accountId));
    }

    @GetMapping
    String show(Principal principal, @PathVariable @DateTimeFormat(pattern = "uuuu-MM") YearMonth month,
                @PathVariable long accountId, Model model) {
        return view(PilotIdentity.ownerId(principal), month, accountId, model);
    }

    @PostMapping({"", "/{entryId}"})
    String save(Principal principal, @PathVariable @DateTimeFormat(pattern = "uuuu-MM") YearMonth month,
                @PathVariable long accountId, @PathVariable(required = false) Long entryId,
                @RequestParam Map<String, String> fields, Model model, HttpServletResponse response) {
        String owner = PilotIdentity.ownerId(principal);
        String path = path(month, accountId);
        ledger.accountName(owner, accountId).orElseThrow(InvestmentLedgerController::notFound);
        Entry entry;
        try {
            entry = parse(entryId == null ? 0 : entryId, fields);
        } catch (IllegalArgumentException invalid) {
            model.addAttribute("error", invalid.getMessage());
            model.addAttribute("draft", fields);
            model.addAttribute("draftId", entryId);
            response.setStatus(HttpStatus.UNPROCESSABLE_CONTENT.value());
            return view(owner, month, accountId, model);
        }
        boolean saved = entryId == null ? ledger.add(owner, accountId, entry) : ledger.update(owner, accountId, entry);
        if (!saved) throw notFound();
        return "redirect:" + path;
    }

    @PostMapping("/opening")
    String saveOpening(Principal principal, @PathVariable @DateTimeFormat(pattern = "uuuu-MM") YearMonth month,
                       @PathVariable long accountId, @RequestParam Map<String, String> fields,
                       Model model, HttpServletResponse response) {
        String owner = PilotIdentity.ownerId(principal);
        String path = path(month, accountId);
        ledger.accountName(owner, accountId).orElseThrow(InvestmentLedgerController::notFound);
        InvestmentLedger.Opening opening;
        try {
            long value = Rubles.parse(fields.get("openingValue"));
            if (value < 0) throw new IllegalArgumentException("Укажите неотрицательную стоимость.");
            opening = new InvestmentLedger.Opening(parseDate(field(fields, "openingDate"),
                    "Укажите дату начальной позиции."), value);
        } catch (IllegalArgumentException invalid) {
            model.addAttribute("openingError", invalid.getMessage());
            model.addAttribute("openingDraft", fields);
            response.setStatus(HttpStatus.UNPROCESSABLE_CONTENT.value());
            return view(owner, month, accountId, model);
        }
        if (!ledger.saveOpening(owner, accountId, opening)) throw notFound();
        return "redirect:" + path + "#opening-position";
    }

    private String view(String owner, YearMonth month, long accountId, Model model) {
        String path = path(month, accountId);
        var name = ledger.accountName(owner, accountId).orElseThrow(InvestmentLedgerController::notFound);
        var entries = ledger.read(owner, accountId);
        Object draftId = model.getAttribute("draftId");
        if (draftId != null && entries.stream().noneMatch(entry -> draftId.equals(entry.id()))) {
            throw notFound();
        }
        model.addAttribute("accountName", name);
        model.addAttribute("period", month);
        model.addAttribute("ledgerPath", path);
        model.addAttribute("types", Type.values());
        model.addAttribute("entries", entries);
        model.addAttribute("opening", ledger.opening(owner, accountId).orElse(null));
        model.addAttribute("newFields", draftId == null && model.containsAttribute("draft")
                ? model.getAttribute("draft") : Map.of("currency", "RUB"));
        return "investment-ledger";
    }

    private static String path(YearMonth month, long accountId) {
        if (month.getYear() < 1 || month.getYear() > 9999) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return "/investments/" + month + "/accounts/" + accountId + "/ledger";
    }

    private static Entry parse(long id, Map<String, String> fields) {
        String date = field(fields, "date");
        parseDate(date, "Укажите дату операции.");
        Type type;
        try {
            type = Type.valueOf(field(fields, "type"));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Выберите тип операции.");
        }
        String currency = field(fields, "currency").toUpperCase(Locale.ROOT);
        if (!currency.matches("[A-Z]{3}")) {
            throw new IllegalArgumentException("Укажите трёхбуквенный код валюты.");
        }
        String instrument = field(fields, "instrument");
        if (instrument.length() > 120 || (type.trade() && instrument.isEmpty())
                || (type.transfer() && !instrument.isEmpty())) {
            throw new IllegalArgumentException("Для покупки и продажи укажите инструмент до 120 символов. Для перевода оставьте поле пустым.");
        }
        return new Entry(id, date, type, instrument,
                decimal(fields, "units", "Количество", type.trade(), type.trade()),
                decimal(fields, "unitPrice", "Цена за единицу", type.trade(), type.trade()),
                decimal(fields, "amount", "Сумма", !type.trade(), !type.trade()), currency,
                decimal(fields, "fee", "Комиссия", false, true));
    }

    private static LocalDate parseDate(String date, String error) {
        if (date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            try {
                LocalDate parsed = LocalDate.parse(date);
                if (parsed.getYear() > 0) return parsed;
            } catch (DateTimeParseException invalid) {
                throw new IllegalArgumentException(error);
            }
        }
        throw new IllegalArgumentException(error);
    }

    private static String field(Map<String, String> fields, String key) {
        return fields.getOrDefault(key, "").strip();
    }

    private static String decimal(Map<String, String> fields, String key, String label,
                                  boolean required, boolean applicable) {
        String value = field(fields, key).replace(',', '.');
        if (!required && value.isEmpty()) return "";
        if (!applicable) throw new IllegalArgumentException("Оставьте поле «" + label + "» пустым для этого типа операции.");
        if (!value.matches("[0-9]{1,18}(\\.[0-9]{1,12})?")
                || (required && new BigDecimal(value).signum() == 0)) {
            throw new IllegalArgumentException("Проверьте поле «" + label + "».");
        }
        return value;
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
