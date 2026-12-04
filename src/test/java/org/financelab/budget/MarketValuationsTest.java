package org.financelab.budget;

import static org.junit.jupiter.api.Assertions.*;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;

class MarketValuationsTest {
    private static final String SHARE = "XX0000000017";
    private static final String BOND = "XX0000000025";
    private final MarketValuations valuations = new MarketValuations(true, new StandardEnvironment(), null);

    @Test
    void usesLatestEligibleTradeAcrossNonTradingDaysAndMarksStaleQuotes() {
        var trades = List.of(trade(SHARE, "2026-11-25", InvestmentLedger.Type.BUY, "3"),
                trade(SHARE, "2026-11-26", InvestmentLedger.Type.SELL, "1"),
                trade(SHARE, "2026-12-10", InvestmentLedger.Type.SELL, "2"));

        assertNull(position(trades, "2026-11-25").tradeDate());
        assertEquals("230", position(trades, "2026-11-26").value());
        var weekend = position(trades, "2026-11-29");
        assertEquals("240", weekend.value());
        assertEquals("2026-11-27", weekend.tradeDate());
        assertEquals(2L, weekend.ageDays().longValue());
        assertFalse(position(trades, "2026-12-04").stale());
        var stale = position(trades, "2026-12-05");
        assertTrue(stale.stale());
        assertEquals("240", stale.value());
        assertTrue(valuations.asOf(trades, LocalDate.parse("2026-12-10")).isEmpty());
    }

    @Test
    void appliesBondPriceToNominalAndAddsAccruedInterestPerUnit() {
        var bond = position(List.of(trade(BOND, "2026-11-26", InvestmentLedger.Type.BUY, "2")),
                "2026-11-28");

        assertEquals("DEMO-B", bond.board());
        assertEquals("RUB", bond.currency());
        assertEquals("% от номинала", bond.quoteUnit());
        assertEquals("95", bond.price());
        assertEquals("1000", bond.nominal());
        assertEquals("10", bond.accrued());
        assertEquals("1900", bond.cleanValue());
        assertEquals("1920", bond.value());
        assertEquals("2026-11-27", bond.tradeDate());
    }

    @Test
    void unknownSyntheticInstrumentsHaveNoQuote() {
        assertNull(position(List.of(trade("MANUAL", "2026-11-26", InvestmentLedger.Type.BUY, "1")),
                "2026-11-28").value());
    }

    @Test
    void combinesConfirmedTradesAndKeepsAmbiguousExecutionsUnpriced() {
        String fund = "XX0000000033";
        var buy = InvestmentLedger.Type.BUY;
        var sell = InvestmentLedger.Type.SELL;
        var trades = List.of(trade("DEMOF", "2026-11-23", buy, "1"),
                trade(fund, "2026-11-24", sell, "1"),
                trade(fund, "2026-11-25", buy, "0.5"),
                trade("DEMOF", "2026-11-26", buy, "0.5"),
                trade("DEMO", "2026-11-25", buy, "1"),
                trade("DEMO", "2026-11-26", sell, "1"),
                trade(fund, "2026-11-29", buy, "10"));
        var date = LocalDate.parse("2026-11-28");
        java.util.function.Function<ExposureMappings.DatedTicker, String> identity =
                ticker -> valuations.stableInstrumentId(ticker.ticker(), ticker.date());
        var positions = valuations.identifiedPositions(trades, date, identity,
                id -> valuations.verifiedQuote(id, date, identity));

        assertEquals(3, positions.size());
        var confirmed = positions.getFirst();
        assertEquals(fund, confirmed.instrument());
        assertEquals("1", confirmed.units());
        assertEquals("40", confirmed.value());
        assertEquals("RUB", confirmed.currency());
        var ambiguous = positions.subList(1, 3);
        assertEquals(List.of("1", "-1"), ambiguous.stream().map(MarketValuations.Position::units).toList());
        assertTrue(ambiguous.stream().allMatch(row -> row.instrument().equals("DEMO") && row.value() == null));
    }

    private MarketValuations.Position position(List<InvestmentLedger.Entry> trades, String date) {
        return valuations.asOf(trades, LocalDate.parse(date)).getFirst();
    }

    private static InvestmentLedger.Entry trade(String instrument, String date, InvestmentLedger.Type type,
                                                  String units) {
        return new InvestmentLedger.Entry(0, date, type, instrument, units, "100", "", "RUB", "");
    }
}
