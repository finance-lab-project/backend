package org.financelab.budget;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.function.Function;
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
        return positions(entries, date, instrument -> {
            try {
                return synthetic ? DEMO_QUOTES.stream()
                        .filter(candidate -> candidate.instrument().equals(instrument) && !candidate.tradeDate().isAfter(date))
                        .max(Comparator.comparing(Quote::tradeDate)).orElse(null) : moex.latest(instrument, date);
            } catch (ResponseStatusException unavailable) {
                if (!allowUnavailableQuotes) throw unavailable;
                return null;
            }
        });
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
            BigDecimal units = new BigDecimal(entry.units());
            holdings.merge(MoexQuotes.holdingKey(entry.instrument()),
                    entry.type() == InvestmentLedger.Type.SELL ? units.negate() : units,
                    BigDecimal::add);
        }
        return holdings.entrySet().stream().filter(entry -> entry.getValue().signum() != 0)
                .map(entry -> value(entry.getKey(), entry.getValue(), date, quoteAtDate.apply(entry.getKey()))).toList();
    }

    private Position value(String instrument, BigDecimal units, LocalDate date, Quote quote) {
        if (quote == null) {
            return new Position(instrument, display(units), null, null, null, null, null, null,
                    null, false, null, null, null, null);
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
