package org.financelab.budget;

import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.security.Principal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import org.financelab.budget.InvestmentLedger.Entry;
import org.financelab.budget.InvestmentLedger.Type;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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
    private final ExchangeRates rates;
    private final CurrencyBalances currencies;
    private final StockRefreshes stockRefreshes;
    private final InvestmentOverview overview;

    InvestmentLedgerController(InvestmentLedger ledger, InstrumentCatalogue catalogue, MarketValuations valuations,
                               ExchangeRates rates, CurrencyBalances currencies, StockRefreshes stockRefreshes,
                               InvestmentOverview overview) {
        this.ledger = ledger;
        this.catalogue = catalogue;
        this.valuations = valuations;
        this.rates = rates;
        this.currencies = currencies;
        this.stockRefreshes = stockRefreshes;
        this.overview = overview;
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
        return stockRefreshes.current(owner, ledger.read(owner, accountId), Clock.systemUTC());
    }

    @PostMapping(value = "/valuations", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    String refreshQuotes(Principal principal, @PathVariable long accountId, HttpServletResponse response) {
        String owner = PilotIdentity.ownerId(principal);
        ledger.accountName(owner, accountId).orElseThrow(InvestmentLedgerController::notFound);
        response.setHeader("Cache-Control", "no-store");
        var saved = stockRefreshes.refresh(accountId, ledger.read(owner, accountId), Clock.systemUTC());
        if (saved.succeededAt() != null) response.setHeader("X-Quote-Refreshed-At", saved.succeededAt());
        return saved.positions();
    }

    @GetMapping("/overview")
    String overview(Principal principal, @PathVariable @DateTimeFormat(pattern = "uuuu-MM") YearMonth month,
                    @PathVariable long accountId, Model model, HttpServletResponse response) {
        path(month, accountId);
        String owner = PilotIdentity.ownerId(principal);
        ledger.accountName(owner, accountId).orElseThrow(InvestmentLedgerController::notFound);
        response.setHeader("Cache-Control", "no-store");
        model.addAttribute("snapshot", overview.forMonth(owner, accountId, month));
        return "investment-overview :: content";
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
        ExchangeRates.Rate rate;
        try {
            entry = parse(entryId == null ? 0 : entryId, fields);
            LocalDate date = LocalDate.parse(entry.date());
            String manual = field(fields, "exchangeRate");
            var previous = entryId == null ? null : ledger.read(owner, accountId).stream()
                    .filter(item -> item.id() == entryId).findFirst()
                    .orElseThrow(InvestmentLedgerController::notFound);
            if (!manual.isEmpty() && !entry.currency().equals("RUB")) {
                BigDecimal value = ExchangeRates.decimal(manual, 12);
                if (value.signum() == 0) throw new IllegalArgumentException(InterfaceLanguage.text("fx.positive-rate"));
                rate = new ExchangeRates.Rate(value, date, "Ручной курс");
            } else {
                rate = previous != null && previous.date().equals(entry.date()) && previous.currency().equals(entry.currency())
                        ? ledger.savedRate(previous) : null;
                if (rate == null) rate = rates.applicable(entry.currency(), date);
            }
        } catch (IllegalArgumentException invalid) {
            model.addAttribute("error", invalid.getMessage());
            model.addAttribute("draft", fields);
            model.addAttribute("draftId", entryId);
            response.setStatus(HttpStatus.UNPROCESSABLE_CONTENT.value());
            return view(owner, month, accountId, model);
        }
        String ticker = MoexQuotes.holdingKey(entry.instrument());
        String identity = entry.type().trade() && !MoexQuotes.isIsin(ticker)
                ? valuations.stableInstrumentId(ticker, LocalDate.parse(entry.date())) : null;
        boolean saved = entryId == null ? ledger.add(owner, accountId, entry, rate, identity)
                : ledger.update(owner, accountId, entry, rate, identity);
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
            if (value < 0) throw new IllegalArgumentException(InterfaceLanguage.text("ledger.invalid-opening-value"));
            opening = new InvestmentLedger.Opening(parseDate(field(fields, "openingDate"),
                    InterfaceLanguage.text("ledger.invalid-opening-date")), value);
        } catch (IllegalArgumentException invalid) {
            model.addAttribute("openingError", invalid.getMessage());
            model.addAttribute("openingDraft", fields);
            response.setStatus(HttpStatus.UNPROCESSABLE_CONTENT.value());
            return view(owner, month, accountId, model);
        }
        if (!ledger.saveOpening(owner, accountId, opening)) throw notFound();
        return "redirect:" + path + "#opening-position";
    }

    @PostMapping("/import")
    String importTrade(Principal principal, @PathVariable @DateTimeFormat(pattern = "uuuu-MM") YearMonth month,
                       @PathVariable long accountId, @RequestParam("row") String row) {
        String owner = PilotIdentity.ownerId(principal);
        String path = path(month, accountId);
        ledger.accountName(owner, accountId).orElseThrow(InvestmentLedgerController::notFound);
        var lines = row.lines().limit(2).toList();
        String[] columns = (lines.isEmpty() ? "" : lines.getFirst()).split("\t", -1);
        String key = columns[0].strip();
        Entry entry = lines.size() == 1 ? parseImportedTrade(columns, key) : null;
        String reason = "incomplete";
        ExchangeRates.Rate rate = null;
        if (entry != null) {
            List<String> matches = null;
            try {
                matches = catalogue.exactMatches(entry.instrument());
            } catch (ResponseStatusException unavailable) {
                if (unavailable.getStatusCode() != HttpStatus.SERVICE_UNAVAILABLE) throw unavailable;
            }
            if (matches == null) reason = "catalogue-unavailable";
            else if (matches.isEmpty()) reason = "unknown";
            else if (matches.size() > 1) reason = "ambiguous";
            else {
                reason = "accepted";
                entry = new Entry(0, entry.date(), entry.type(), matches.getFirst(), entry.units(),
                        entry.unitPrice(), entry.amount(), entry.currency(), entry.fee());
                rate = rates.applicable(entry.currency(), LocalDate.parse(entry.date()));
            }
        }
        if (!ledger.importTrade(owner, accountId, key, row, reason, entry, rate)) throw notFound();
        return "redirect:" + path + "#trade-import";
    }

    private static Entry parseImportedTrade(String[] columns, String key) {
        if (key.isEmpty() || columns.length < 7 || columns.length > 8) return null;
        try {
            Entry entry = parse(0, Map.of("date", columns[1], "type", columns[2], "instrument", columns[3],
                    "units", columns[4], "unitPrice", columns[5], "currency", columns[6],
                    "fee", columns.length == 8 ? columns[7] : ""));
            return entry.type().trade() ? entry : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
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
        model.addAttribute("periodTitle", BudgetPeriod.title(month));
        model.addAttribute("valuationDate", currencies.valuationDate(month));
        model.addAttribute("ledgerPath", path);
        model.addAttribute("stockRefresh", stockRefreshes.forDisplay(owner, accountId, entries));
        model.addAttribute("types", Type.values());
        model.addAttribute("instrumentTypes", List.of("unknown", "equity", "bond", "fund", "cash", "other"));
        model.addAttribute("entries", entries);
        var imports = ledger.importedTrades(owner, accountId);
        model.addAttribute("tradeImports", imports);
        model.addAttribute("importedEntryIds", imports.stream().map(InvestmentLedger.ImportedTrade::transactionId)
                .filter(id -> id != 0).collect(Collectors.toSet()));
        var historical = new LinkedHashMap<Long, InvestmentLedger.Historical>();
        var totals = new LinkedHashMap<String, BigDecimal>();
        BigDecimal total = BigDecimal.ZERO;
        boolean complete = true;
        for (var entry : entries) {
            var rate = ledger.savedRate(entry);
            BigDecimal converted = rate == null ? null : ExchangeRates.money(rate.convert(entry.gross()));
            historical.put(entry.id(), new InvestmentLedger.Historical(rate, converted));
            totals.merge(entry.currency(), entry.gross(), BigDecimal::add);
            if (converted == null) complete = false;
            else total = total.add(converted);
        }
        model.addAttribute("historical", historical);
        model.addAttribute("historicalOriginal", totals);
        if (complete) model.addAttribute("historicalTotal", total);
        model.addAttribute("opening", ledger.opening(owner, accountId).orElse(null));
        ledger.latestSnapshot(owner, accountId, month).ifPresent(snapshot -> {
            var recordedMonth = YearMonth.parse(snapshot.period());
            model.addAttribute("snapshot", snapshot);
            model.addAttribute("snapshotValue", currencies.closingValue(recordedMonth, snapshot.closingValue(),
                    currencies.closing(accountId, recordedMonth)));
        });
        var movements = InvestmentLedger.movements(entries, month, historical);
        model.addAttribute("movements", movements.original());
        model.addAttribute("rubMovement", movements.rubles());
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
        parseDate(date, InterfaceLanguage.text("ledger.invalid-date"));
        Type type;
        try {
            type = Type.valueOf(field(fields, "type"));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(InterfaceLanguage.text("ledger.invalid-type"));
        }
        String currency = field(fields, "currency").toUpperCase(Locale.ROOT);
        if (!currency.matches("[A-Z]{3}")) {
            throw new IllegalArgumentException(InterfaceLanguage.text("ledger.invalid-currency"));
        }
        String instrument = field(fields, "instrument");
        if (instrument.length() > 120 || (type.trade() && instrument.isEmpty())
                || (type.transfer() && !instrument.isEmpty())) {
            throw new IllegalArgumentException(InterfaceLanguage.text("ledger.invalid-instrument"));
        }
        String instrumentType = field(fields, "instrumentType");
        if (!type.trade() || instrumentType.isEmpty()) instrumentType = "unknown";
        if (!instrumentType.equals("unknown") && !ExposureMappings.CLASSES.contains(instrumentType)) {
            throw new IllegalArgumentException(InterfaceLanguage.text("ledger.invalid-instrument"));
        }
        return new Entry(id, date, type, instrument,
                decimal(fields, "units", "ledger.units", type.trade(), type.trade()),
                decimal(fields, "unitPrice", "ledger.unit-price", type.trade(), type.trade()),
                monetary(fields, "amount", "ledger.amount", !type.trade(), !type.trade(), currency), currency,
                monetary(fields, "fee", "ledger.fee-short", false, true, currency), instrumentType);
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

    private static String monetary(Map<String, String> fields, String key, String labelKey,
                                   boolean required, boolean applicable, String currency) {
        String value = decimal(fields, key, labelKey, required, applicable);
        if (!value.isEmpty() && ("RUB".equals(currency) || ExchangeRates.FOREIGN.contains(currency))
                && new BigDecimal(value).stripTrailingZeros().scale() > 2) {
            throw new IllegalArgumentException(InterfaceLanguage.text("fx.field-scale", InterfaceLanguage.text(labelKey)));
        }
        return value;
    }

    private static String decimal(Map<String, String> fields, String key, String labelKey,
                                  boolean required, boolean applicable) {
        String value = field(fields, key).replace(',', '.');
        if (!required && value.isEmpty()) return "";
        if (!applicable) {
            throw new IllegalArgumentException(InterfaceLanguage.text("ledger.inapplicable-field", InterfaceLanguage.text(labelKey)));
        }
        if (!value.matches("[0-9]{1,18}(\\.[0-9]{1,12})?")
                || (required && new BigDecimal(value).signum() == 0)) {
            throw new IllegalArgumentException(InterfaceLanguage.text("ledger.invalid-field", InterfaceLanguage.text(labelKey)));
        }
        return value;
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
