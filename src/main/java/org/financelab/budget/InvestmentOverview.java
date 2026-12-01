package org.financelab.budget;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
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
                    List<MarketValuations.Position> holdings, Map<String, Performance> performance) {}

    record CurrencySummary(String currency, String value, String cash, String inflows, String outflows,
                           String netTransfers, String payouts, String change, String profit) {}

    Snapshot forMonth(String owner, Long accountId, YearMonth month) {
        LocalDate today = period.todayInMoscow();
        LocalDate start = month.atDay(1);
        LocalDate date = month.atEndOfMonth().isBefore(today) ? month.atEndOfMonth() : today;
        if (date.isBefore(start)) return new Snapshot(date, false, false, List.of(), List.of(), Map.of());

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
        var performance = performance(entries, currencies, unknownOpening, date);
        var totals = currencies.stream().map(currency -> {
            var in = inflows.getOrDefault(currency, ZERO);
            var out = outflows.getOrDefault(currency, ZERO);
            var value = unknownOpening || closing.incompleteCurrencies.contains(currency)
                    ? null : closing.value.getOrDefault(currency, ZERO);
            var change = value != null && !includesOpeningDay && !opening.incompleteCurrencies.contains(currency)
                    ? value.subtract(opening.value.getOrDefault(currency, ZERO)) : null;
            var netTransfers = in.subtract(out);
            var currencyMismatch = performance.get(currency).lastCurrencyMismatch();
            var profit = change == null || (currencyMismatch != null && !currencyMismatch.isBefore(start))
                    ? null : change.subtract(netTransfers);
            return new CurrencySummary(currency, display(value), display(unknownOpening ? null : closing.cash.getOrDefault(currency, ZERO)),
                    display(in), display(out), display(netTransfers), display(payouts.getOrDefault(currency, ZERO)),
                    display(change), display(profit));
        }).toList();
        return new Snapshot(date, !totals.isEmpty(), unknownOpening, totals, closing.holdings, performance);
    }

    record Performance(String netInvested, String profit, String drawdown, LocalDate firstObservation, LocalDate peakDate,
                       boolean incomplete, LocalDate lastCurrencyMismatch) {}

    private Map<String, Performance> performance(List<InvestmentLedger.Entry> entries, Set<String> currencies,
                                                  boolean unknownOpening, LocalDate date) {
        var tracks = new TreeMap<String, PerformanceTrack>();
        var currencyMismatches = new TreeMap<String, LocalDate>();
        currencies.forEach(currency -> tracks.put(currency, new PerformanceTrack(unknownOpening)));
        if (!unknownOpening && !entries.isEmpty()) {
            var days = new TreeSet<LocalDate>();
            var flows = new TreeMap<LocalDate, Map<String, BigDecimal>>();
            var quotes = new TreeMap<String, NavigableMap<LocalDate, MarketValuations.Quote>>();
            for (var entry : entries) {
                LocalDate day = LocalDate.parse(entry.date());
                days.add(day);
                if (entry.type() == InvestmentLedger.Type.TRANSFER_IN
                        || entry.type() == InvestmentLedger.Type.TRANSFER_OUT) {
                    var flow = entry.type() == InvestmentLedger.Type.TRANSFER_IN ? entry.gross() : entry.gross().negate();
                    flows.computeIfAbsent(day, ignored -> new TreeMap<>()).merge(entry.currency(), flow, BigDecimal::add);
                }
                if (entry.type().trade()) quotes.putIfAbsent(MoexQuotes.holdingKey(entry.instrument()), null);
            }
            LocalDate firstDay = days.first();
            quotes.replaceAll((instrument, ignored) -> valuations.history(instrument, firstDay, date));
            var unquotedUnits = new TreeMap<String, Map<String, BigDecimal>>();
            for (var entry : entries.reversed()) {
                if (!entry.type().trade()) continue;
                var instrument = MoexQuotes.holdingKey(entry.instrument());
                var series = quotes.get(instrument);
                var tradeDay = LocalDate.parse(entry.date());
                var quote = series.floorEntry(tradeDay);
                // A later quote can identify the denomination, never the earlier valuation.
                if (quote == null) quote = series.firstEntry();
                if (quote != null) {
                    recordCurrencyMismatch(currencyMismatches, tradeDay, entry.currency(), quote.getValue().currency());
                } else {
                    var unitsByCurrency = unquotedUnits.computeIfAbsent(instrument, ignored -> new TreeMap<>());
                    recordUnquotedTrade(currencyMismatches, unitsByCurrency, tradeDay, entry);
                }
            }
            for (var series : quotes.values()) {
                for (LocalDate quoteDate : series.keySet()) {
                    addObservation(days, quoteDate, firstDay, date);
                    addObservation(days, MarketValuations.firstStaleDate(quoteDate), firstDay, date);
                }
            }
            days.add(date);
            Map<String, String> lastQuoteCurrencies = Map.of();
            for (LocalDate day : days) {
                // Compare against holdings entering the day, including positions closed that day.
                lastQuoteCurrencies.forEach((instrument, previous) -> {
                    var quote = quotes.get(instrument).floorEntry(day);
                    if (quote != null) {
                        recordCurrencyMismatch(currencyMismatches, day, previous, quote.getValue().currency());
                    }
                });
                var holdings = valuations.positions(entries, day, instrument -> {
                    var quote = quotes.get(instrument).floorEntry(day);
                    return quote == null ? null : quote.getValue();
                });
                var openCurrencies = new TreeMap<String, String>();
                for (var position : holdings) {
                    var current = position.currency();
                    openCurrencies.put(position.instrument(),
                            current == null ? lastQuoteCurrencies.get(position.instrument()) : current);
                }
                lastQuoteCurrencies = openCurrencies;
                var valuation = snapshot(entries, day, holdings, true);
                var dayFlows = flows.getOrDefault(day, Map.of());
                tracks.forEach((currency, track) -> track.observe(day,
                        valuation.incompleteCurrencies.contains(currency) ? null : valuation.value.getOrDefault(currency, ZERO),
                        dayFlows.getOrDefault(currency, ZERO)));
            }
        }
        var result = new TreeMap<String, Performance>();
        tracks.forEach((currency, track) -> result.put(currency,
                track.result(!unknownOpening, currencyMismatches.get(currency))));
        return result;
    }

    private static void recordUnquotedTrade(Map<String, LocalDate> affected, Map<String, BigDecimal> unitsByCurrency,
                                            LocalDate day, InvestmentLedger.Entry trade) {
        var units = new BigDecimal(trade.units());
        var currency = trade.currency();
        var signedUnits = trade.type() == InvestmentLedger.Type.SELL ? units.negate() : units;
        var remaining = unitsByCurrency.getOrDefault(currency, ZERO).add(signedUnits);
        unitsByCurrency.remove(currency);
        // Offset units in the trade currency first. A foreign balance requires conversion.
        for (var balance : unitsByCurrency.entrySet()) {
            var openUnits = balance.getValue();
            if (remaining.signum() * openUnits.signum() >= 0) continue;
            recordCurrencyMismatch(affected, day, currency, balance.getKey());
            var offset = remaining.abs().min(openUnits.abs()).multiply(BigDecimal.valueOf(openUnits.signum()));
            balance.setValue(openUnits.subtract(offset));
            remaining = remaining.add(offset);
        }
        if (remaining.signum() != 0) unitsByCurrency.put(currency, remaining);
        unitsByCurrency.values().removeIf(balance -> balance.signum() == 0);
    }

    private static void recordCurrencyMismatch(Map<String, LocalDate> affected, LocalDate day,
                                               String from, String to) {
        if (from == null || to == null || from.equals(to)) return;
        for (String currency : List.of(from, to)) {
            affected.merge(currency, day, (a, b) -> a.isAfter(b) ? a : b);
        }
    }

    private static void addObservation(Set<LocalDate> days, LocalDate day, LocalDate first, LocalDate last) {
        if (!day.isBefore(first) && !day.isAfter(last)) days.add(day);
    }

    private static class PerformanceTrack {
        private BigDecimal invested = ZERO;
        private BigDecimal previous = ZERO;
        private Fraction relativeToPeak = Fraction.ONE;
        private LocalDate firstObservation;
        private LocalDate peakDate;
        private boolean incomplete;

        PerformanceTrack(boolean incomplete) {
            this.incomplete = incomplete;
        }

        void observe(LocalDate day, BigDecimal value, BigDecimal flow) {
            invested = invested.add(flow);
            // A flow-only close preserves the return index even when the balance crosses zero.
            if (firstObservation != null && value != null && value.subtract(flow).compareTo(previous) == 0) {
                previous = value;
                return;
            }
            // With a positive prior close, validate the valuation before the current day's flow below.
            boolean hasPositiveBase = firstObservation != null && previous.signum() > 0;
            if (value == null || (value.signum() < 0 && !hasPositiveBase)) {
                incomplete = true;
                previous = value;
                firstObservation = peakDate = null;
                return;
            }

            // The first reliable positive close establishes the high-water mark.
            if (firstObservation == null || (previous.signum() == 0 && flow.signum() <= 0 && value.signum() > 0)) {
                if (value.signum() > 0) {
                    firstObservation = peakDate = day;
                    relativeToPeak = Fraction.ONE;
                }
            } else if (previous.signum() != 0 || flow.signum() > 0) {
                // Same-day external flows are applied at the close, except when funding an empty portfolio.
                var base = hasPositiveBase ? previous : flow;
                var beforeFlow = hasPositiveBase ? value.subtract(flow) : value;
                if (previous.signum() < 0 || beforeFlow.signum() < 0) {
                    incomplete = true;
                    firstObservation = peakDate = value.signum() > 0 ? day : null;
                    relativeToPeak = Fraction.ONE;
                } else {
                    // Keep the ratio exact so returning to a prior high preserves its first date.
                    relativeToPeak = relativeToPeak.times(Fraction.ratio(beforeFlow, base));
                    if (relativeToPeak.compareTo(Fraction.ONE) > 0) {
                        relativeToPeak = Fraction.ONE;
                        peakDate = day;
                    }
                }
            }
            previous = value;
        }

        Performance result(boolean knownCapital, LocalDate lastCurrencyMismatch) {
            if (lastCurrencyMismatch != null) {
                return new Performance(knownCapital ? display(invested) : null, null, null, null, null,
                        true, lastCurrencyMismatch);
            }
            var change = relativeToPeak.minusOne();
            var drawdown = firstObservation == null ? null : new BigDecimal(change.numerator()).movePointRight(2)
                    .divide(new BigDecimal(change.denominator()), 2, RoundingMode.HALF_UP);
            var profit = knownCapital && previous != null ? previous.subtract(invested) : null;
            return new Performance(knownCapital ? display(invested) : null, signed(profit), signed(drawdown),
                    firstObservation, peakDate, incomplete, null);
        }
    }

    private record Valuation(Map<String, BigDecimal> cash, Map<String, BigDecimal> value,
                             Set<String> incompleteCurrencies, List<MarketValuations.Position> holdings) {}

    private Valuation snapshot(List<InvestmentLedger.Entry> entries, LocalDate date) {
        return snapshot(entries, date, valuations.asOf(entries, date, true), false);
    }

    private Valuation snapshot(List<InvestmentLedger.Entry> entries, LocalDate date,
                               List<MarketValuations.Position> holdings, boolean requireFreshPrices) {
        var cash = new TreeMap<String, BigDecimal>();
        for (var entry : entries) {
            if (!LocalDate.parse(entry.date()).isAfter(date)) {
                cash.merge(entry.currency(), entry.netCash(), BigDecimal::add);
            }
        }
        var value = new TreeMap<>(cash);
        var incompleteCurrencies = new TreeSet<String>();
        for (var holding : holdings) {
            if (holding.value() == null || (requireFreshPrices && holding.stale())) {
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

    private static String signed(BigDecimal value) {
        if (value == null) return null;
        if (value.signum() == 0) return "0";
        return (value.signum() < 0 ? "−" : "+") + display(value.abs());
    }

    private static String display(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros().toPlainString();
    }
}
