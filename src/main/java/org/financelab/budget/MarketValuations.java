package org.financelab.budget;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.function.Function;
import org.financelab.budget.ExposureMappings.DatedTicker;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
class MarketValuations {
    private static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");
    private static final int STALE_AFTER_DAYS = 7;
    private static final String SYNTHETIC_SOURCE = "Синтетические данные (формат MOEX)";
    private static final List<Quote> DEMO_QUOTES = List.of(
            new Quote("DRAWDEMO", LocalDate.of(2026, 11, 26), "DEMO-S", "RUB",
                    new BigDecimal("120"), null, null),
            new Quote("DRAWDEMO", LocalDate.of(2026, 11, 27), "DEMO-S", "RUB",
                    new BigDecimal("108"), null, null),
            new Quote("DRAWDEMO", LocalDate.of(2027, 1, 28), "DEMO-S", "RUB",
                    new BigDecimal("110"), null, null),
            new Quote("FXSWITCH", LocalDate.of(2026, 11, 26), "DEMO-S", "RUB",
                    new BigDecimal("100"), null, null),
            new Quote("FXSWITCH", LocalDate.of(2026, 11, 27), "DEMO-S", "USD",
                    BigDecimal.ONE, null, null),
            new Quote("FXDEMO", LocalDate.of(2026, 11, 27), "DEMO-S", "USD",
                    new BigDecimal("60"), null, null),
            new Quote("XX0000000017", LocalDate.of(2026, 11, 26), "DEMO-S", "RUB",
                    new BigDecimal("115"), null, null),
            new Quote("XX0000000017", LocalDate.of(2026, 11, 27), "DEMO-S", "RUB",
                    new BigDecimal("120"), null, null),
            new Quote("XX0000000033", LocalDate.of(2026, 11, 27), "DEMO-F", "RUB",
                    new BigDecimal("40"), null, null),
            new Quote("XX0000000025", LocalDate.of(2026, 11, 27), "DEMO-B", "RUB",
                    new BigDecimal("95"), new BigDecimal("1000"), new BigDecimal("10")));

    static LocalDate firstStaleDate(LocalDate quoteDate) {
        return quoteDate.plusDays(STALE_AFTER_DAYS + 1);
    }

    record Quote(String instrument, LocalDate tradeDate, String board, String currency,
                 BigDecimal price, BigDecimal nominal, BigDecimal accrued) {
        boolean bond() { return nominal != null; }

        BigDecimal cleanUnitValue() {
            return bond() ? nominal.multiply(price).movePointLeft(2) : price;
        }
    }

    record Position(String instrument, String units, String source, String board, String currency,
                    String quoteUnit, String price, String tradeDate, Long ageDays, boolean stale,
                    String nominal, String accrued, String cleanValue, String value) {}

    private final boolean synthetic;

    private final MoexQuotes moex;

    MarketValuations(@Value("${budget.instrument-catalogue.synthetic:false}") boolean synthetic,
                     Environment environment, MoexQuotes moex) {
        this.synthetic = synthetic || environment.acceptsProfiles(Profiles.of("demo"));
        this.moex = moex;
    }

    List<Position> current(List<InvestmentLedger.Entry> entries) {
        return asOf(entries, LocalDate.now(MOSCOW));
    }

    List<Position> asOf(List<InvestmentLedger.Entry> entries, LocalDate date) {
        return asOf(entries, date, false);
    }

    List<Position> asOf(List<InvestmentLedger.Entry> entries, LocalDate date, boolean allowUnavailableQuotes) {
        return positions(entries, date, instrument -> quoteAt(instrument, date, allowUnavailableQuotes));
    }

    @Nullable String stableInstrumentId(String instrument, LocalDate tradeDate) {
        String key = MoexQuotes.holdingKey(instrument);
        if (MoexQuotes.isIsin(key)) return key;
        return synthetic ? InstrumentCatalogue.syntheticInstrumentId(key) : moex.stableInstrumentId(key, tradeDate);
    }

    Function<DatedTicker, String> identities(String owner, ExposureMappings mappings) {
        var saved = mappings.aliases(owner);
        var resolved = new LinkedHashMap<DatedTicker, String>();
        return ticker -> {
            if (!resolved.containsKey(ticker)) resolved.put(ticker, resolveInstrument(owner, ticker, mappings, saved));
            return resolved.get(ticker);
        };
    }

    private String resolveInstrument(String owner, DatedTicker ticker, ExposureMappings mappings,
                                     Map<DatedTicker, String> savedAliases) {
        String key = ticker.ticker();
        if (MoexQuotes.isIsin(key)) return key;
        String saved = savedAliases.get(ticker);
        if (ExposureMappings.UNRESOLVED.equals(saved) || key.equals(saved)) return ExposureMappings.UNRESOLVED;
        String observed = stableInstrumentId(key, ticker.date());
        if (observed == null) return saved;
        if (observed.equals(key)) return mappings.markAmbiguous(owner, ticker);
        if (observed.equals(saved)) return saved;
        return mappings.recordAlias(owner, ticker, observed);
    }

    String holdingId(InvestmentLedger.Entry entry, Function<DatedTicker, String> identify) {
        String ticker = MoexQuotes.holdingKey(entry.instrument());
        String id = identify.apply(new DatedTicker(ticker, LocalDate.parse(entry.date())));
        return MoexQuotes.isIsin(id) ? id : ticker;
    }

    List<Position> identifiedPositions(List<InvestmentLedger.Entry> entries, LocalDate date,
                                       Function<DatedTicker, String> identify, Function<String, Quote> quoteAt) {
        var resolved = new LinkedHashMap<String, BigDecimal>();
        var unpriced = new ArrayList<Position>();
        for (var entry : entries) {
            if (!entry.type().trade() || LocalDate.parse(entry.date()).isAfter(date)) continue;
            String id = holdingId(entry, identify);
            BigDecimal units = signedUnits(entry);
            if (MoexQuotes.isIsin(id)) {
                resolved.merge(id, units, BigDecimal::add);
            } else {
                // A trade without a stable identity cannot offset another trade.
                unpriced.add(value(id, units, date, null));
            }
        }
        var positions = new ArrayList<>(valueHoldings(resolved, date, quoteAt));
        positions.addAll(unpriced);
        return positions;
    }

    @Nullable Quote verifiedQuote(String id, LocalDate date, Function<DatedTicker, String> datedIdentity) {
        try {
            return ledgerQuote(id, date, datedIdentity);
        } catch (ResponseStatusException unavailable) {
            return null;
        }
    }

    // Use only identities available offline when interpreting a previously saved manual snapshot.
    Function<DatedTicker, String> savedIdentities(String owner, ExposureMappings mappings) {
        var saved = mappings.aliases(owner);
        return key -> {
            if (MoexQuotes.isIsin(key.ticker())) return key.ticker();
            if (saved.containsKey(key)) return saved.get(key);
            return synthetic ? InstrumentCatalogue.syntheticInstrumentId(key.ticker()) : null;
        };
    }

    @Nullable Quote ledgerQuote(String id, LocalDate date, Function<DatedTicker, String> identify) {
        return synthetic ? quoteAt(id, date, false) : moex.latest(id, date, identify);
    }

    private Quote quoteAt(String instrument, LocalDate date, boolean allowUnavailableQuotes) {
        try {
            return synthetic ? DEMO_QUOTES.stream()
                    .filter(candidate -> candidate.instrument().equals(instrument) && !candidate.tradeDate().isAfter(date))
                    .max(Comparator.comparing(Quote::tradeDate)).orElse(null) : moex.latest(instrument, date);
        } catch (ResponseStatusException unavailable) {
            if (!allowUnavailableQuotes) throw unavailable;
            return null;
        }
    }

    NavigableMap<LocalDate, Quote> history(String instrument, LocalDate from, LocalDate till) {
        var quotes = new TreeMap<LocalDate, Quote>();
        if (synthetic) {
            for (var quote : DEMO_QUOTES) {
                if (quote.instrument().equals(instrument) && !quote.tradeDate().isAfter(till)) {
                    quotes.put(quote.tradeDate(), quote);
                }
            }
            return quotes;
        }
        try {
            return moex.history(instrument, from.minusDays(STALE_AFTER_DAYS), till);
        } catch (ResponseStatusException unavailable) {
            return quotes;
        }
    }

    List<Position> positions(List<InvestmentLedger.Entry> entries, LocalDate date, Function<String, Quote> quoteAtDate) {
        Map<String, BigDecimal> holdings = new LinkedHashMap<>();
        for (var entry : entries) {
            if (!entry.type().trade() || LocalDate.parse(entry.date()).isAfter(date)) continue;
            holdings.merge(MoexQuotes.holdingKey(entry.instrument()), signedUnits(entry), BigDecimal::add);
        }
        return valueHoldings(holdings, date, quoteAtDate);
    }

    static BigDecimal signedUnits(InvestmentLedger.Entry entry) {
        BigDecimal units = new BigDecimal(entry.units());
        return entry.type() == InvestmentLedger.Type.SELL ? units.negate() : units;
    }

    private List<Position> valueHoldings(Map<String, BigDecimal> holdings, LocalDate date,
                                         Function<String, Quote> quoteAtDate) {
        return holdings.entrySet().stream().filter(entry -> entry.getValue().signum() != 0)
                .map(entry -> value(entry.getKey(), entry.getValue(), date, quoteAtDate.apply(entry.getKey()))).toList();
    }

    static Position withoutQuote(String instrument, String units) {
        return new Position(instrument, units, null, null, null, null, null, null,
                null, false, null, null, null, null);
    }

    private Position value(String instrument, BigDecimal units, LocalDate date, Quote quote) {
        if (quote == null) {
            return withoutQuote(instrument, display(units));
        }
        long age = ChronoUnit.DAYS.between(quote.tradeDate(), date);
        BigDecimal clean = quote.cleanUnitValue().multiply(units);
        BigDecimal value = quote.bond()
                ? quote.accrued() == null ? null : clean.add(quote.accrued().multiply(units))
                : clean;
        return new Position(instrument, display(units), synthetic ? SYNTHETIC_SOURCE : "MOEX ISS", quote.board(), quote.currency(),
                quote.bond() ? "% от номинала" : "за единицу", display(quote.price()), quote.tradeDate().toString(),
                age, !date.isBefore(firstStaleDate(quote.tradeDate())), display(quote.nominal()), display(quote.accrued()),
                quote.bond() ? display(clean) : null, display(value));
    }

    private static String display(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros().toPlainString();
    }
}
