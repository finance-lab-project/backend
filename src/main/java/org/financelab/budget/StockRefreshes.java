package org.financelab.budget;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Service
class StockRefreshes {
    record Saved(String succeededAt, String positions, boolean failed) {}

    private final JdbcClient jdbc;
    private final MarketValuations markets;
    private final JsonMapper json;
    private final ExposureMappings mappings;
    private final TransactionTemplate transactions;

    StockRefreshes(JdbcClient jdbc, MarketValuations markets, JsonMapper json, ExposureMappings mappings,
                   TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.markets = markets;
        this.json = json;
        this.mappings = mappings;
        this.transactions = transactions;
    }

    Saved saved(long account) {
        return jdbc.sql("SELECT succeeded_at, positions, failed FROM investment_stock_refresh WHERE account_id = ?")
                .param(account).query((rs, i) -> new Saved(rs.getString(1), rs.getString(2), rs.getBoolean(3)))
                .optional().orElse(new Saved(null, "[]", false));
    }

    List<MarketValuations.Quote> retainedQuotes(long account, LocalDate date) {
        return jdbc.sql("""
                SELECT evidence FROM investment_verified_quote q JOIN (
                    SELECT instrument, max(trade_date) AS trade_date FROM investment_verified_quote
                    WHERE account_id = :account AND trade_date <= :date GROUP BY instrument
                ) latest USING (instrument, trade_date) WHERE q.account_id = :account
                """).param("account", account).param("date", date.toString())
                .query((rs, i) -> json.readValue(rs.getString(1), MarketValuations.Quote.class)).list();
    }

    void retain(long account, MarketValuations.Quote quote) {
        jdbc.sql("""
                INSERT INTO investment_verified_quote(account_id, instrument, trade_date, evidence) VALUES (?, ?, ?, ?)
                ON CONFLICT(account_id, instrument, trade_date) DO UPDATE SET evidence = excluded.evidence
                """).params(account, quote.instrument(), quote.tradeDate().toString(), json.writeValueAsString(quote)).update();
    }

    private List<MarketValuations.Quote> verifiedQuotes(String owner, List<InvestmentLedger.Entry> entries, LocalDate date) {
        var identify = markets.identities(owner, mappings);
        var quotes = new ArrayList<MarketValuations.Quote>();
        markets.identifiedPositions(entries, date, identify, id -> {
            var quote = markets.verifiedQuote(id, date, identify);
            if (quote != null) quotes.add(quote);
            return quote;
        });
        return quotes;
    }

    @Transactional(readOnly = true)
    Saved forDisplay(String owner, long account, List<InvestmentLedger.Entry> entries) {
        var receipt = saved(account);
        if (receipt.succeededAt() == null) return receipt;
        boolean identifiedReceipt = jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM investment_identified_refresh WHERE account_id = ? AND succeeded_at = ?)
                """).params(account, receipt.succeededAt()).query(Boolean.class).single();
        if (identifiedReceipt) return receipt;

        var old = Arrays.asList(json.readValue(receipt.positions(), MarketValuations.Position[].class));
        var date = Instant.parse(receipt.succeededAt()).atZone(ZoneId.of("Europe/Moscow")).toLocalDate();
        boolean tickerTrade = entries.stream().anyMatch(e -> e.type().trade()
                && !LocalDate.parse(e.date()).isAfter(date) && !MoexQuotes.isIsin(MoexQuotes.holdingKey(e.instrument())));
        boolean rawQuote = old.stream().anyMatch(p -> !MoexQuotes.isIsin(p.instrument()) && p.tradeDate() != null);
        if (!tickerTrade && !rawQuote) return receipt;
        // Later edits can invalidate a reconstruction. Only ISIN-keyed cached prices can be shown as verified.
        if (!quantities(old).equals(quantities(markets.positions(entries, date, id -> null)))) {
            if (!rawQuote) return receipt;
            var historical = old.stream().map(p -> MoexQuotes.isIsin(p.instrument()) ? p
                    : MarketValuations.withoutQuote(p.instrument(), p.units())).toList();
            return new Saved(receipt.succeededAt(), json.writeValueAsString(historical), receipt.failed());
        }

        var quotes = new HashMap<String, MarketValuations.Quote>();
        for (var p : old) {
            if (MoexQuotes.isIsin(p.instrument()) && p.tradeDate() != null) {
                quotes.put(p.instrument(), new MarketValuations.Quote(p.instrument(), LocalDate.parse(p.tradeDate()),
                        p.board(), p.currency(), new BigDecimal(p.price()), decimal(p.nominal()), decimal(p.accrued())));
            }
        }
        var positions = markets.identifiedPositions(entries, date, markets.savedIdentities(owner, mappings), quotes::get);
        return new Saved(receipt.succeededAt(), json.writeValueAsString(positions), receipt.failed());
    }

    private static BigDecimal decimal(String value) {
        return value == null ? null : new BigDecimal(value);
    }

    private static Map<String, BigDecimal> quantities(List<MarketValuations.Position> positions) {
        var result = new HashMap<String, BigDecimal>();
        for (var p : positions) result.merge(p.instrument(), new BigDecimal(p.units()), BigDecimal::add);
        result.replaceAll((id, n) -> n.stripTrailingZeros());
        return result;
    }

    List<MarketValuations.Position> current(String owner, List<InvestmentLedger.Entry> entries, Clock clock) {
        var date = LocalDate.now(clock.withZone(ZoneId.of("Europe/Moscow")));
        var identify = markets.identities(owner, mappings);
        return markets.identifiedPositions(entries, date, identify, id -> markets.ledgerQuote(id, date, identify));
    }

    private boolean lostLegacyQuote(String owner, List<InvestmentLedger.Entry> entries, Saved prior,
                                    List<MarketValuations.Position> fresh) {
        if (prior.succeededAt() == null) return false;
        var rawPriced = new HashSet<String>();
        for (var p : json.readValue(prior.positions(), MarketValuations.Position[].class)) {
            if (!MoexQuotes.isIsin(p.instrument()) && p.tradeDate() != null) rawPriced.add(p.instrument());
        }
        if (rawPriced.isEmpty()) return false;
        var date = Instant.parse(prior.succeededAt()).atZone(ZoneId.of("Europe/Moscow")).toLocalDate();
        var identify = markets.savedIdentities(owner, mappings);
        var missing = new HashSet<String>();
        fresh.stream().filter(p -> p.tradeDate() == null).forEach(p -> missing.add(p.instrument()));
        return entries.stream().filter(e -> e.type().trade() && !LocalDate.parse(e.date()).isAfter(date)
                        && rawPriced.contains(MoexQuotes.holdingKey(e.instrument())))
                .anyMatch(e -> {
                    var ticker = new ExposureMappings.DatedTicker(
                            MoexQuotes.holdingKey(e.instrument()), LocalDate.parse(e.date()));
                    var id = identify.apply(ticker);
                    return MoexQuotes.isIsin(id) && missing.contains(id);
                });
    }

    Saved refresh(long account, List<InvestmentLedger.Entry> entries, Clock clock) {
        var date = LocalDate.now(clock.withZone(ZoneId.of("Europe/Moscow")));
        String owner = jdbc.sql("SELECT owner FROM investment_account WHERE id = ?").param(account).query(String.class).single();
        var quotes = verifiedQuotes(owner, entries, date);
        List<MarketValuations.Position> positions;
        try {
            positions = current(owner, entries, clock);
        } catch (ResponseStatusException unavailable) {
            saveRefresh(owner, entries, account, quotes, null, clock);
            throw unavailable;
        }
        var saved = saveRefresh(owner, entries, account, quotes, positions, clock);
        if (saved == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        return saved;
    }

    private @Nullable Saved saveRefresh(String owner, List<InvestmentLedger.Entry> entries, long account, List<MarketValuations.Quote> quotes,
                                        @Nullable List<MarketValuations.Position> positions, Clock clock) {
        return transactions.execute(status -> {
            quotes.forEach(quote -> retain(account, quote));
            if (positions != null && !lostLegacyQuote(owner, entries, saved(account), positions)) {
                var saved = saveSnapshot(account, positions, clock);
                if (saved != null) return saved;
            }
            jdbc.sql("""
                    INSERT INTO investment_stock_refresh (account_id, failed) VALUES (?, 1)
                    ON CONFLICT (account_id) DO UPDATE SET failed = 1
                    """).param(account).update();
            return null;
        });
    }

    private @Nullable Saved saveSnapshot(long account, List<MarketValuations.Position> positions, Clock clock) {
        if (positions.isEmpty()) {
            jdbc.sql("UPDATE investment_stock_refresh SET failed = 0 WHERE account_id = ?").param(account).update();
            return new Saved(null, "[]", false);
        }
        if (positions.stream().noneMatch(position -> position.tradeDate() != null)) return null;
        var result = new Saved(clock.instant().toString(), json.writeValueAsString(positions), false);
        // Keep the last snapshot if an open verified holding loses its dated quote.
        // The legacy guard above handles ticker prices using dated trade identities.
        var unpricedIsins = positions.stream().filter(p -> p.tradeDate() == null)
                .map(MarketValuations.Position::instrument).filter(MoexQuotes::isIsin).toList();
        int written = jdbc.sql("""
                INSERT INTO investment_stock_refresh (account_id, succeeded_at, positions, failed) VALUES (?, ?, ?, 0)
                ON CONFLICT (account_id) DO UPDATE SET succeeded_at = excluded.succeeded_at,
                    positions = excluded.positions, failed = 0
                WHERE NOT EXISTS (
                    SELECT 1 FROM json_each(investment_stock_refresh.positions) prior
                    JOIN json_each(?) unpriced ON unpriced.value = (prior.value ->> 'instrument')
                    WHERE prior.value ->> 'tradeDate' IS NOT NULL
                )
                """).params(account, result.succeededAt(), result.positions(), json.writeValueAsString(unpricedIsins)).update();
        if (written == 0) return null;
        jdbc.sql("""
                INSERT INTO investment_identified_refresh(account_id, succeeded_at) VALUES (?, ?)
                ON CONFLICT(account_id) DO UPDATE SET succeeded_at = excluded.succeeded_at
                """).params(account, result.succeededAt()).update();
        return result;
    }
}
