package org.financelab.budget;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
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

    private List<MarketValuations.Quote> verifiedQuotes(long account, List<InvestmentLedger.Entry> entries, LocalDate date) {
        String owner = jdbc.sql("SELECT owner FROM investment_account WHERE id = ?").param(account).query(String.class).single();
        var identify = markets.identities(owner, mappings);
        var quotes = new ArrayList<MarketValuations.Quote>();
        markets.identifiedPositions(entries, date, identify, id -> {
            var quote = markets.verifiedQuote(id, date, identify);
            if (quote != null) quotes.add(quote);
            return quote;
        });
        return quotes;
    }

    Saved refresh(long account, List<InvestmentLedger.Entry> entries, Clock clock) {
        var date = LocalDate.now(clock.withZone(ZoneId.of("Europe/Moscow")));
        var quotes = verifiedQuotes(account, entries, date);
        List<MarketValuations.Position> positions;
        try {
            positions = markets.asOf(entries, date);
        } catch (ResponseStatusException unavailable) {
            saveRefresh(account, quotes, null, clock);
            throw unavailable;
        }
        var saved = saveRefresh(account, quotes, positions, clock);
        if (saved == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        return saved;
    }

    private @Nullable Saved saveRefresh(long account, List<MarketValuations.Quote> quotes,
                                        @Nullable List<MarketValuations.Position> positions, Clock clock) {
        return transactions.execute(status -> {
            quotes.forEach(quote -> retain(account, quote));
            if (positions != null) {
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
        // A never-quoted holding can coexist with dated quotes. Keep the whole last snapshot
        // if an open holding that previously had a dated quote no longer has one.
        int written = jdbc.sql("""
                INSERT INTO investment_stock_refresh (account_id, succeeded_at, positions, failed) VALUES (?, ?, ?, 0)
                ON CONFLICT (account_id) DO UPDATE SET succeeded_at = excluded.succeeded_at,
                    positions = excluded.positions, failed = 0
                WHERE NOT EXISTS (
                    SELECT 1 FROM json_each(investment_stock_refresh.positions) prior
                    JOIN json_each(excluded.positions) fresh
                        ON (fresh.value ->> 'instrument') = (prior.value ->> 'instrument')
                    WHERE prior.value ->> 'tradeDate' IS NOT NULL AND fresh.value ->> 'tradeDate' IS NULL
                )
                """).params(account, result.succeededAt(), result.positions()).update();
        return written == 0 ? null : result;
    }
}
