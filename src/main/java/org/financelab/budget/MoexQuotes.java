package org.financelab.budget;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
class MoexQuotes {
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_-]{1,32}");
    private static final Pattern ISIN = Pattern.compile("[A-Z]{2}[A-Z0-9]{9}[0-9]");
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final JsonMapper json = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private final URI base;

    MoexQuotes() {
        this(URI.create("https://iss.moex.com/iss/"));
    }

    MoexQuotes(URI base) {
        this.base = base;
    }

    MarketValuations.Quote latest(String instrument, LocalDate date) {
        // Ledger entries can also contain free-form names. Only send exchange identifiers.
        if (!IDENTIFIER.matcher(instrument).matches()) return null;
        try {
            var quotes = lookup(instrument, null, date);
            return quotes.isEmpty() ? null : quotes.lastEntry().getValue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable(interrupted);
        } catch (IOException | RuntimeException failed) {
            throw unavailable(failed);
        }
    }

    NavigableMap<LocalDate, MarketValuations.Quote> history(String instrument, LocalDate from, LocalDate till) {
        if (!IDENTIFIER.matcher(instrument).matches()) return new TreeMap<>();
        try {
            return lookup(instrument, from, till);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable(interrupted);
        } catch (IOException | RuntimeException failed) {
            throw unavailable(failed);
        }
    }

    static boolean isIsin(String identifier) {
        return ISIN.matcher(identifier).matches();
    }

    static String holdingKey(String instrument) {
        return IDENTIFIER.matcher(instrument).matches() ? instrument.toUpperCase(Locale.ROOT) : instrument;
    }

    private NavigableMap<LocalDate, MarketValuations.Quote> lookup(String instrument, LocalDate from, LocalDate date)
            throws IOException, InterruptedException {
        String identifier = instrument.toUpperCase(Locale.ROOT);
        String security = identifier;
        if (isIsin(identifier)) {
            security = rows("securities.json?iss.only=securities&q=" + identifier, "securities").stream()
                    .filter(match -> identifier.equals(field(match, "isin")))
                    .map(match -> field(match, "secid")).findFirst().orElse("");
            if (!security.matches("[A-Za-z0-9_-]+")) return new TreeMap<>();
        }
        var boards = rows("securities/" + security + ".json?iss.only=boards", "boards");
        for (var listing : boards) {
            String market = field(listing, "market");
            if (!"stock".equals(field(listing, "engine"))
                    || !("shares".equals(market) || "bonds".equals(market))
                    || !"1".equals(field(listing, "is_primary"))) continue;
            String board = field(listing, "boardid");
            String ticker = field(listing, "secid");
            if (!board.matches("[A-Za-z0-9_-]+") || !ticker.matches("[A-Za-z0-9_-]+")) {
                throw new IOException("Invalid ISS listing");
            }
            String lastSession = field(listing, "history_till");
            LocalDate end = lastSession.isEmpty() ? date : LocalDate.parse(lastSession);
            if (end.isAfter(date)) end = date;
            // Anchor the window to available history so suspended instruments can still be valued.
            LocalDate recentFrom = end.minusDays(30);
            String path = "history/engines/stock/markets/" + market + "/boards/" + board
                    + "/securities/" + ticker + ".json?iss.only=history,history.cursor";
            if (from != null) {
                return closes(path + "&from=" + from + "&till=" + date, listing, instrument, market, date, false);
            }
            var latest = closes(path + "&from=" + recentFrom + "&till=" + date, listing, instrument, market, date, true);
            if (!latest.isEmpty()) return latest;

            LocalDate olderTill = recentFrom.minusDays(1);
            String firstSession = field(listing, "history_from");
            LocalDate olderFrom = firstSession.isEmpty() ? LocalDate.of(1970, 1, 1) : LocalDate.parse(firstSession);
            return olderFrom.isAfter(olderTill) ? new TreeMap<>()
                    : closes(path + "&from=" + olderFrom + "&till=" + olderTill,
                            listing, instrument, market, olderTill, true);
        }
        return new TreeMap<>();
    }

    private NavigableMap<LocalDate, MarketValuations.Quote> closes(String path, Map<String, JsonNode> listing,
            String instrument, String market, LocalDate till, boolean latestOnly) throws IOException, InterruptedException {
        var quotes = new TreeMap<LocalDate, MarketValuations.Quote>();
        long start = 0;
        while (true) {
            var page = fetch(path + "&start=" + start);
            for (var trade : rows(page, "history")) {
                BigDecimal price = decimal(trade, "CLOSE");
                if (price == null) continue;
                LocalDate tradeDate = LocalDate.parse(field(trade, "TRADEDATE"));
                if (tradeDate.isAfter(till) || quotes.containsKey(tradeDate)
                        || (latestOnly && !quotes.isEmpty() && tradeDate.isBefore(quotes.lastKey()))) continue;
                boolean bond = market.equals("bonds");
                BigDecimal nominal = bond ? decimal(trade, "FACEVALUE") : null;
                String currency = currency(field(trade, "CURRENCYID"));
                if (currency.isEmpty()) currency = currency(field(listing, "currencyid"));
                if (!currency.matches("[A-Z]{3}")) throw new IOException("Missing ISS quote currency");
                // The valuation uses one currency for nominal and accrued interest.
                if (bond && (nominal == null || !currency.equals(currency(field(trade, "FACEUNIT"))))) continue;
                if (latestOnly) quotes.clear();
                quotes.put(tradeDate, new MarketValuations.Quote(instrument, tradeDate, field(listing, "boardid"), currency, price, nominal,
                        bond ? decimal(trade, "ACCRUEDINT") : null));
            }
            var cursor = rows(page, "history.cursor");
            if (cursor.size() != 1) throw new IOException("Invalid ISS history cursor");
            var position = cursor.getFirst();
            long index = Long.parseLong(field(position, "INDEX"));
            long total = Long.parseLong(field(position, "TOTAL"));
            long pageSize = Long.parseLong(field(position, "PAGESIZE"));
            if (index != start || total < 0 || pageSize <= 0) {
                throw new IOException("Invalid ISS history cursor");
            }
            if (pageSize >= total - start) break;
            start += pageSize;
        }
        return quotes;
    }

    private List<Map<String, JsonNode>> rows(String path, String table) throws IOException, InterruptedException {
        return rows(fetch(path), table);
    }

    private JsonNode fetch(String path) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(base.resolve(path + "&iss.meta=off")).timeout(TIMEOUT).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("ISS returned HTTP " + response.statusCode());
        return json.readTree(response.body());
    }

    private static List<Map<String, JsonNode>> rows(JsonNode page, String table) throws IOException {
        var block = page.path(table);
        var columns = block.path("columns");
        var data = block.path("data");
        if (!columns.isArray() || !data.isArray()) throw new IOException("Missing ISS table " + table);
        List<Map<String, JsonNode>> rows = new ArrayList<>();
        for (var row : data) {
            if (!row.isArray() || row.size() != columns.size()) throw new IOException("Invalid ISS row");
            Map<String, JsonNode> values = new HashMap<>();
            for (int index = 0; index < columns.size(); index++) {
                values.put(columns.get(index).asText(), row.get(index));
            }
            rows.add(values);
        }
        return rows;
    }

    private static String field(Map<String, JsonNode> row, String key) {
        var value = row.get(key);
        return value == null || value.isNull() ? "" : value.asText();
    }

    private static BigDecimal decimal(Map<String, JsonNode> row, String key) {
        String value = field(row, key);
        return value.isEmpty() ? null : new BigDecimal(value);
    }

    private static String currency(String code) {
        return "SUR".equals(code) ? "RUB" : code;
    }

    private static ResponseStatusException unavailable(Exception cause) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "MOEX ISS unavailable", cause);
    }
}
