package org.financelab.budget;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.springframework.stereotype.Component;

@Component
class InvestmentOverview {
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private final InvestmentLedger ledger;
    private final MarketValuations valuations;
    private final BudgetPeriod period;

    InvestmentOverview(InvestmentLedger ledger, MarketValuations valuations, BudgetPeriod period) {
        this.ledger = ledger;
        this.valuations = valuations;
        this.period = period;
    }

    record Snapshot(LocalDate date, boolean hasEntries, boolean unknownOpeningComposition, List<CurrencySummary> totals,
                    List<MarketValuations.Position> holdings) {}

    record CurrencySummary(String currency, String value, String cash, String inflows, String outflows,
                           String netTransfers, String payouts, String change, String profit) {}

    Snapshot forMonth(String owner, Long accountId, YearMonth month) {
        LocalDate today = period.todayInMoscow();
        LocalDate start = month.atDay(1);
        LocalDate date = month.atEndOfMonth().isBefore(today) ? month.atEndOfMonth() : today;
        if (date.isBefore(start)) return new Snapshot(date, false, false, List.of(), List.of());

        var history = ledger.overviewHistory(owner, accountId, date);
        var entries = history.entries();
        boolean unknownOpening = history.unknownOpeningComposition();
        boolean includesOpeningDay = history.latestOpening() != null && !history.latestOpening().isBefore(start);
        var closing = snapshot(entries, date);
        var opening = snapshot(entries, start.minusDays(1));
        var inflows = new TreeMap<String, BigDecimal>();
        var outflows = new TreeMap<String, BigDecimal>();
        var payouts = new TreeMap<String, BigDecimal>();
        for (var entry : entries) {
            LocalDate day = LocalDate.parse(entry.date());
            if (day.isBefore(start) || day.isAfter(date)) continue;
            switch (entry.type()) {
                case TRANSFER_IN -> inflows.merge(entry.currency(), entry.gross(), BigDecimal::add);
                case TRANSFER_OUT -> outflows.merge(entry.currency(), entry.gross(), BigDecimal::add);
                case DIVIDEND, COUPON, INTEREST -> payouts.merge(entry.currency(), entry.gross(), BigDecimal::add);
                default -> { }
            }
        }

        var currencies = new TreeSet<>(closing.value.keySet());
        currencies.addAll(opening.value.keySet());
        if (history.latestOpening() != null) currencies.add("RUB");
        var totals = currencies.stream().map(currency -> {
            var in = inflows.getOrDefault(currency, ZERO);
            var out = outflows.getOrDefault(currency, ZERO);
            var value = unknownOpening || closing.incompleteCurrencies.contains(currency)
                    ? null : closing.value.getOrDefault(currency, ZERO);
            var change = value != null && !includesOpeningDay && !opening.incompleteCurrencies.contains(currency)
                    ? value.subtract(opening.value.getOrDefault(currency, ZERO)) : null;
            var netTransfers = in.subtract(out);
            var profit = change == null ? null : change.subtract(netTransfers);
            return new CurrencySummary(currency, display(value), display(unknownOpening ? null : closing.cash.getOrDefault(currency, ZERO)),
                    display(in), display(out), display(netTransfers), display(payouts.getOrDefault(currency, ZERO)),
                    display(change), display(profit));
        }).toList();
        return new Snapshot(date, !totals.isEmpty(), unknownOpening, totals, closing.holdings);
    }

    private record Valuation(Map<String, BigDecimal> cash, Map<String, BigDecimal> value,
                             Set<String> incompleteCurrencies, List<MarketValuations.Position> holdings) {}

    private Valuation snapshot(List<InvestmentLedger.Entry> entries, LocalDate date) {
        var cash = new TreeMap<String, BigDecimal>();
        for (var entry : entries) {
            if (!LocalDate.parse(entry.date()).isAfter(date)) {
                cash.merge(entry.currency(), entry.netCash(), BigDecimal::add);
            }
        }
        var value = new TreeMap<>(cash);
        var holdings = valuations.asOf(entries, date, true);
        var incompleteCurrencies = new TreeSet<String>();
        for (var holding : holdings) {
            if (holding.value() == null) {
                if (holding.currency() != null) {
                    incompleteCurrencies.add(holding.currency());
                    value.putIfAbsent(holding.currency(), ZERO);
                } else {
                    incompleteCurrencies.addAll(positionCurrencies(entries, date, holding.instrument()));
                }
            } else {
                value.merge(holding.currency(), new BigDecimal(holding.value()), BigDecimal::add);
            }
        }
        return new Valuation(cash, value, incompleteCurrencies, holdings);
    }

    private static List<String> positionCurrencies(List<InvestmentLedger.Entry> entries, LocalDate date,
                                                   String instrument) {
        // Without a quote, use the ledger currencies with outstanding units for this instrument.
        var unitsByCurrency = new TreeMap<String, BigDecimal>();
        for (var entry : entries) {
            if (!entry.type().trade() || LocalDate.parse(entry.date()).isAfter(date)
                    || !instrument.equals(MoexQuotes.holdingKey(entry.instrument()))) continue;
            var units = new BigDecimal(entry.units());
            unitsByCurrency.merge(entry.currency(),
                    entry.type() == InvestmentLedger.Type.SELL ? units.negate() : units, BigDecimal::add);
        }
        return unitsByCurrency.entrySet().stream().filter(entry -> entry.getValue().signum() != 0)
                .map(Map.Entry::getKey).toList();
    }

    private static String display(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros().toPlainString();
    }
}
