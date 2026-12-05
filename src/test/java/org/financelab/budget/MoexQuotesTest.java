package org.financelab.budget;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.web.server.ResponseStatusException;

class MoexQuotesTest {
    @Test
    void identifiesPositionsUsingTheExecutionDateForMoexDirectoryEvidence() throws IOException {
        String ticker = "TEST";
        String isin = "XX0000000017";
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/iss/securities.json", exchange -> reply(exchange, 200, """
                {"securities":{"columns":["secid","isin"],"data":[["TEST","XX0000000017"]]}}
                """));
        server.start();
        try {
            var provider = new MoexQuotes(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/iss/"));
            var valuations = new MarketValuations(false, new StandardEnvironment(), provider);
            var today = LocalDate.now(ZoneId.of("Europe/Moscow"));
            var trades = List.of(
                    new InvestmentLedger.Entry(1, today.minusDays(1).toString(), InvestmentLedger.Type.SELL,
                            ticker, "1", "40", "", "RUB", ""),
                    new InvestmentLedger.Entry(2, today.toString(), InvestmentLedger.Type.BUY,
                            ticker, "1", "40", "", "RUB", ""));
            var positions = valuations.identifiedPositions(trades, today,
                    dated -> valuations.stableInstrumentId(dated.ticker(), dated.date()),
                    id -> new MarketValuations.Quote(id, today, "TQBR", "RUB", BigDecimal.valueOf(40), null, null));

            assertEquals(2, positions.size());
            var current = positions.getFirst();
            assertEquals(isin, current.instrument());
            assertEquals("1", current.units());
            assertEquals("40", current.value());
            var older = positions.get(1);
            assertEquals(ticker, older.instrument());
            assertEquals("-1", older.units());
            assertNull(older.value());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fetchesPublishedSessionsAgainOnRefreshAndKeepsThePriorTradeOnAHoliday() throws IOException {
        var calls = new AtomicInteger();
        var revision = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/iss/securities/TEST.json", exchange -> {
            calls.incrementAndGet();
            reply(exchange, 200, """
                    {"boards":{"columns":["secid","boardid","market","engine","is_primary","history_from",
                    "history_till","currencyid"],"data":[["TEST","TQBR","shares","stock",1,
                    "2026-09-30","2026-11-05","SUR"]]}}
                    """);
        });
        server.createContext("/iss/history/engines/stock/markets/shares/boards/TQBR/securities/TEST.json",
                exchange -> {
                    calls.incrementAndGet();
                    var query = List.of(exchange.getRequestURI().getQuery().split("&"));
                    int version = revision.get();
                    if (!query.contains("iss.only=history,history.cursor")) {
                        reply(exchange, 400, "");
                        return;
                    }
                    if (version == 4) {
                        boolean older = query.contains("from=2026-09-30") && query.contains("till=2026-10-05");
                        String history = older
                                ? "[[\"2026-09-30\",110]]"
                                : "[[\"2026-11-04\",null],[\"2026-11-05\",null]]";
                        int total = older ? 1 : 2;
                        reply(exchange, 200, """
                                {"history":{"columns":["TRADEDATE","CLOSE"],"data":%s},
                                "history.cursor":{"columns":["INDEX","TOTAL","PAGESIZE"],"data":[[0,%d,100]]}}
                                """.formatted(history, total));
                        return;
                    }
                    if (version == 3 && query.contains("start=2")) {
                        reply(exchange, 503, "");
                        return;
                    }
                    if (version >= 2 && query.contains("start=2")) {
                        reply(exchange, 200, """
                                {"history":{"columns":["TRADEDATE","CLOSE"],
                                "data":[["2026-11-06",130],["2026-11-07",135]]},
                                "history.cursor":{"columns":["INDEX","TOTAL","PAGESIZE"],"data":[[2,4,2]]}}
                                """);
                        return;
                    }
                    if (!query.contains("start=0")) {
                        reply(exchange, 400, "");
                        return;
                    }
                    String newer = version == 0 ? "" : ",[\"2026-11-05\",125]";
                    int total = version == 0 ? 1 : version == 1 ? 2 : 4;
                    reply(exchange, 200, """
                            {"history":{"columns":["TRADEDATE","CLOSE"],"data":[["2026-11-03",120]%s]},
                            "history.cursor":{"columns":["INDEX","TOTAL","PAGESIZE"],"data":[[0,%d,2]]}}
                            """.formatted(newer, total));
                });
        server.createContext("/iss/securities.json", exchange -> replyCounted(calls, exchange, """
                {"securities":{"columns":["secid","isin"],"data":[
                ["OTHER","XX0000000033"],["TESTB","XX0000000025"],
                ["SHARED","XX0000000017"],["SHARED","XX0000000025"]]}}
                """));
        server.createContext("/iss/securities/TESTB.json", exchange -> replyCounted(calls, exchange, """
                {"boards":{"columns":["secid","boardid","market","engine","is_primary","history_till"],
                "data":[["TESTB","TQOB","bonds","stock",1,"2026-11-06"]]}}
                """));
        server.createContext("/iss/history/engines/stock/markets/bonds/boards/TQOB/securities/TESTB.json",
                exchange -> replyCounted(calls, exchange, """
                        {"history":{"columns":["TRADEDATE","CLOSE","FACEVALUE","FACEUNIT","ACCRUEDINT","CURRENCYID","SECID"],
                        "data":[["2026-11-06",95.125,1000,"RUB",10.50,"SUR","TESTB"]]},
                        "history.cursor":{"columns":["INDEX","TOTAL","PAGESIZE"],"data":[[0,1,100]]}}
                        """));
        server.start();
        try {
            var provider = new MoexQuotes(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/iss/"));
            var environment = new StandardEnvironment();
            var valuations = new MarketValuations(false, environment, provider);
            var holding = List.of(trade("TEST"));
            assertQuote(valuations.asOf(holding, LocalDate.parse("2026-11-04")).getFirst(),
                    "2026-11-03", 1, "240");
            revision.set(1);
            assertQuote(valuations.asOf(holding, LocalDate.parse("2026-11-06")).getFirst(),
                    "2026-11-05", 1, "250");
            revision.set(2);
            assertQuote(valuations.asOf(holding, LocalDate.parse("2026-11-06")).getFirst(),
                    "2026-11-06", 0, "260");
            revision.set(3);
            assertEquals(503, assertThrows(ResponseStatusException.class,
                    () -> valuations.asOf(holding, LocalDate.parse("2026-11-06"))).getStatusCode().value());
            revision.set(2);
            assertQuote(valuations.asOf(holding, LocalDate.parse("2026-11-06")).getFirst(),
                    "2026-11-06", 0, "260");
            assertEquals(13, calls.get());

            var stale = valuations.asOf(holding, LocalDate.parse("2026-11-28")).getFirst();
            assertQuote(stale, "2026-11-07", 21, "270");
            assertTrue(stale.stale());

            var bond = valuations.asOf(List.of(trade("XX0000000025")), LocalDate.parse("2026-11-06")).getFirst();
            assertEquals("TQOB", bond.board());
            assertEquals("RUB", bond.currency());
            assertEquals("% от номинала", bond.quoteUnit());
            assertEquals("1000", bond.nominal());
            assertEquals("10.5", bond.accrued());
            assertEquals("1902.5", bond.cleanValue());
            assertEquals("1923.5", bond.value());
            assertEquals(19, calls.get());
            var quoteDate = LocalDate.parse("2026-11-06");
            var seen = new java.util.ArrayList<ExposureMappings.DatedTicker>();
            var confirmed = provider.latest("XX0000000025", quoteDate, key -> {
                seen.add(key);
                return "XX0000000025";
            });
            assertEquals(List.of(new ExposureMappings.DatedTicker("TESTB", quoteDate)), seen);
            assertEquals(new BigDecimal("95.125"), confirmed.price());
            assertNull(provider.latest("XX0000000025", quoteDate, key -> "XX0000000017"));
            assertNull(provider.latest("XX0000000025", quoteDate, key -> key.ticker()));

            assertAll("valuation refresh regressions",
                    () -> {
                        var mixedCase = List.of(trade("TEST"), new InvestmentLedger.Entry(0, "2026-11-02",
                                InvestmentLedger.Type.SELL, "test", "1", "100", "", "RUB", ""));
                        var net = valuations.asOf(mixedCase, LocalDate.parse("2026-11-06"));
                        assertEquals(1, net.size());
                        assertEquals("1", net.getFirst().units());
                        assertQuote(net.getFirst(), "2026-11-06", 0, "130");
                    },
                    () -> {
                        revision.set(4);
                        var older = valuations.asOf(holding, LocalDate.parse("2026-11-28")).getFirst();
                        assertQuote(older, "2026-09-30", 59, "220");
                        assertEquals("110", older.price());
                        assertTrue(older.stale());
                    });

            revision.set(2);
            var from = LocalDate.parse("2026-11-01");
            var till = LocalDate.parse("2026-11-06");
            var history = valuations.history("TEST", from, till);
            assertEquals(List.of("2026-11-03", "2026-11-05", "2026-11-06"),
                    history.keySet().stream().map(LocalDate::toString).toList());
            assertEquals(List.of("120", "125", "130"),
                    history.values().stream().map(quote -> quote.price().toPlainString()).toList());
            revision.set(3);
            assertTrue(valuations.history("TEST", from, till).isEmpty());

            var directoryDate = LocalDate.now(java.time.ZoneId.of("Europe/Moscow"));
            int requestsBefore = calls.get();
            assertNull(provider.stableInstrumentId(MoexQuotes.holdingKey("testb"), directoryDate.minusDays(1)));
            assertEquals(requestsBefore, calls.get());
            assertEquals("XX0000000025", provider.stableInstrumentId(MoexQuotes.holdingKey("testb"), directoryDate));
            assertEquals("XX0000000025", provider.stableInstrumentId(MoexQuotes.holdingKey("xx0000000025"), directoryDate));
            assertNull(provider.stableInstrumentId(MoexQuotes.holdingKey("test"), directoryDate));
            assertEquals("SHARED", provider.stableInstrumentId(MoexQuotes.holdingKey("shared"), directoryDate));

            environment.setActiveProfiles("demo");
            int callsBeforeDemo = calls.get();
            var demo = new MarketValuations(false, environment, provider);
            var positions = demo.asOf(List.of(trade("TEST"), trade("XX0000000017")),
                    LocalDate.parse("2026-11-28"));
            assertNull(positions.get(0).tradeDate());
            assertEquals("Синтетические данные (формат MOEX)", positions.get(1).source());
            assertEquals("240", positions.get(1).value());
            assertEquals(callsBeforeDemo, calls.get());
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void valuesSecidOnlyCloseForAnUnambiguousListingAndRejectsReplacement(boolean reused) throws IOException {
        String requested = "XX0000000017";
        var closeDate = LocalDate.parse("2026-11-05");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/iss/securities.json", exchange -> {
            boolean tickerSearch = exchange.getRequestURI().getQuery().contains("q=TESTF");
            String replacement = reused && tickerSearch ? ",[\"TESTF\",\"XX0000000025\"]" : "";
            reply(exchange, 200, """
                    {"securities":{"columns":["secid","isin"],"data":[["TESTF","XX0000000017"]%s]}}
                    """.formatted(replacement));
        });
        server.createContext("/iss/securities/TESTF.json", exchange -> reply(exchange, 200, """
                {"boards":{"columns":["secid","boardid","market","engine","is_primary","history_from",
                "history_till","currencyid"],"data":[["TESTF","TQBR","shares","stock",1,
                "2026-11-05","2026-11-06","SUR"]]}}
                """));
        String history = reused ? """
                {"history":{"columns":["TRADEDATE","CLOSE","SECID","ISIN"],
                "data":[["2026-11-06",4000,"TESTF","XX0000000025"],
                        ["2026-11-05",20,"TESTF",null]]},
                "history.cursor":{"columns":["INDEX","TOTAL","PAGESIZE"],"data":[[0,2,100]]}}
                """ : """
                {"history":{"columns":["TRADEDATE","CLOSE","SECID"],"data":[["2026-11-05",20,"TESTF"]]},
                "history.cursor":{"columns":["INDEX","TOTAL","PAGESIZE"],"data":[[0,1,100]]}}
                """;
        server.createContext("/iss/history/engines/stock/markets/shares/boards/TQBR/securities/TESTF.json",
                exchange -> reply(exchange, 200, history));
        server.start();
        try {
            var provider = new MoexQuotes(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/iss/"));
            var deposit = new InvestmentLedger.Entry(0, "2026-11-01", InvestmentLedger.Type.TRANSFER_IN,
                    "", "", "", "260", "RUB", "");
            var fund = new InvestmentLedger.Entry(0, "2026-11-01", InvestmentLedger.Type.BUY,
                    requested, "2", "100", "", "RUB", "", "fund");
            for (int age : List.of(7, 8)) {
                var date = closeDate.plusDays(age);
                var report = riskReport(provider, date, List.of(deposit, fund));
                var position = report.holdings().getLast();
                assertEquals(requested, position.identifier());
                assertEquals(reused ? 1 : 0, report.unpriced());
                assertEquals(0, new BigDecimal(reused ? "60" : "100").compareTo(report.valued()));
                boolean eligible = !reused && age == 7;
                assertEquals(0, new BigDecimal(eligible ? "100" : "60").compareTo(report.covered()));
                assertEquals(eligible ? Set.of("cash", "fund") : Set.of("cash"), report.ownership().keySet());
                assertEquals(eligible ? Set.of("cash", "unknown") : Set.of("cash"), report.lookThrough().keySet());
                assertEquals(eligible, position.eligible());
                assertEquals(!reused && age == 8 ? 1 : 0, report.excluded());
                if (reused) {
                    assertNull(position.value());
                } else {
                    assertEquals(closeDate.toString(), position.tradeDate());
                    assertEquals(0, new BigDecimal("40").compareTo(position.rubles()));
                }
            }
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void selectsNewestEligibleCloseAcrossPrimaryBoards(boolean firstBoardHasClose) throws IOException {
        String isin = "XX0000000017";
        var date = LocalDate.parse("2026-11-06");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/iss/securities.json", exchange -> reply(exchange, 200, """
                {"securities":{"columns":["secid","isin"],"data":[["TEST","XX0000000017"]]}}
                """));
        server.createContext("/iss/securities/TEST.json", exchange -> reply(exchange, 200, """
                {"boards":{"columns":["secid","boardid","market","engine","is_primary","history_from",
                "history_till","currencyid"],"data":[
                ["TEST","FIRST","shares","stock",1,"2026-11-01","2026-11-06","RUB"],
                ["TEST","SECOND","shares","stock",1,"2026-11-01","2026-11-07","RUB"]]}}
                """));
        String historyPath = "/iss/history/engines/stock/markets/shares/boards/";
        server.createContext(historyPath + "FIRST/securities/TEST.json", exchange -> reply(exchange, 200, """
                {"history":{"columns":["TRADEDATE","CLOSE","SECID","ISIN"],
                "data":[["2026-11-04",%s,"TEST","XX0000000017"]]},
                "history.cursor":{"columns":["INDEX","TOTAL","PAGESIZE"],"data":[[0,1,100]]}}
                """.formatted(firstBoardHasClose ? "15" : "null")));
        server.createContext(historyPath + "SECOND/securities/TEST.json", exchange -> reply(exchange, 200, """
                {"history":{"columns":["TRADEDATE","CLOSE","SECID","ISIN"],"data":[
                ["2026-11-05",20,"TEST","XX0000000017"],
                ["2026-11-07",1000,"TEST","XX0000000017"]]},
                "history.cursor":{"columns":["INDEX","TOTAL","PAGESIZE"],"data":[[0,2,100]]}}
                """));
        server.start();
        try {
            var provider = new MoexQuotes(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/iss/"));
            // Even a matching row ISIN cannot override conflicting evidence for its dated SECID.
            assertNull(provider.latest(isin, date, key -> "XX0000000025"));
            var quote = provider.latest(isin, date, ticker -> null);
            assertEquals(isin, quote.instrument());
            assertEquals(LocalDate.parse("2026-11-05"), quote.tradeDate());
            assertEquals("SECOND", quote.board());
            assertEquals(new BigDecimal("20"), quote.price());

            var report = riskReport(provider, date, List.of(trade(isin)));
            var riskPosition = report.holdings().getLast();
            assertEquals(isin, riskPosition.identifier());
            assertEquals("2026-11-05", riskPosition.tradeDate());
            assertEquals(0, new BigDecimal("40").compareTo(riskPosition.rubles()));
            assertEquals(0, report.unpriced());

            var valuations = new MarketValuations(false, new StandardEnvironment(), provider);
            var valuationDate = date.plusDays(1);
            Function<ExposureMappings.DatedTicker, String> identity = key -> {
                if (!"TEST".equals(key.ticker())) return null;
                return valuationDate.equals(key.date()) ? "XX0000000025" : isin;
            };
            var positions = valuations.identifiedPositions(List.of(trade(isin)), valuationDate, identity,
                    id -> valuations.verifiedQuote(id, valuationDate, identity));

            assertEquals(1, positions.size());
            var position = positions.getFirst();
            assertEquals(isin, position.instrument());
            assertEquals("2", position.units());
            assertEquals("2026-11-05", position.tradeDate());
            assertEquals("40", position.value());
            assertEquals("RUB", position.currency());
        } finally {
            server.stop(0);
        }
    }

    private static CapitalAllocation.Report riskReport(MoexQuotes provider, LocalDate date, List<InvestmentLedger.Entry> entries) {
        var ledger = mock(InvestmentLedger.class);
        when(ledger.overviewHistory("owner", 1L, date)).thenReturn(new InvestmentLedger.OverviewHistory(entries, null, false));
        var rates = mock(ExchangeRates.class);
        when(rates.applicable("RUB", date)).thenReturn(new ExchangeRates.Rate(BigDecimal.ONE, date, "RUB"));
        var markets = new MarketValuations(false, new StandardEnvironment(), provider);
        var allocation = new CapitalAllocation(ledger, markets, rates, mock(ExposureMappings.class), mock(StockRefreshes.class));
        return allocation.at("owner", List.of(new FireStore.Account(1L, "Test", true, null, null, null)), date);
    }

    private static InvestmentLedger.Entry trade(String instrument) {
        return new InvestmentLedger.Entry(0, "2026-11-01", InvestmentLedger.Type.BUY,
                instrument, "2", "100", "", "RUB", "");
    }

    private static void assertQuote(MarketValuations.Position position, String date, long age, String value) {
        assertEquals(date, position.tradeDate());
        assertEquals(age, position.ageDays().longValue());
        assertEquals(value, position.value());
        assertEquals("MOEX ISS", position.source());
        assertEquals("TQBR", position.board());
        assertEquals("RUB", position.currency());
        assertEquals("за единицу", position.quoteUnit());
    }

    private static void replyCounted(AtomicInteger calls, HttpExchange exchange, String json) throws IOException {
        calls.incrementAndGet();
        reply(exchange, 200, json);
    }

    private static void reply(HttpExchange exchange, int status, String json)
            throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var body = exchange.getResponseBody()) {
            body.write(bytes);
        }
    }
}
