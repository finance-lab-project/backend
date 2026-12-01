package org.financelab.budget;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.web.server.ResponseStatusException;

class MoexQuotesTest {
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
                ["OTHER","XX0000000033"],["TESTB","XX0000000025"]]}}
                """));
        server.createContext("/iss/securities/TESTB.json", exchange -> replyCounted(calls, exchange, """
                {"boards":{"columns":["secid","boardid","market","engine","is_primary","history_till"],
                "data":[["TESTB","TQOB","bonds","stock",1,"2026-11-06"]]}}
                """));
        server.createContext("/iss/history/engines/stock/markets/bonds/boards/TQOB/securities/TESTB.json",
                exchange -> replyCounted(calls, exchange, """
                        {"history":{"columns":["TRADEDATE","CLOSE","FACEVALUE","FACEUNIT","ACCRUEDINT","CURRENCYID"],
                        "data":[["2026-11-06",95.125,1000,"RUB",10.50,"SUR"]]},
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
