package org.financelab.budget;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
class ExposureMappings {
    static final Set<String> CLASSES = Set.of("cash", "equity", "bond", "fund", "other");
    private final JdbcClient jdbc;

    ExposureMappings(JdbcClient jdbc) { this.jdbc = jdbc; }

    record Mapping(String instrument, LocalDate effective, String source,
                   Map<String, BigDecimal> classes, Map<String, BigDecimal> currencies, Map<String, BigDecimal> factors) {
        public String classText() { return format(classes); }
        public String currencyText() { return format(currencies); }
        public String factorText() { return format(factors); }
    }

    // A present empty value is a recorded conflict. An absent row has no evidence.
    static final String UNRESOLVED = "";

    record DatedTicker(String ticker, LocalDate date) {}

    Map<DatedTicker, String> aliases(String owner) {
        var result = new LinkedHashMap<DatedTicker, String>();
        jdbc.sql("SELECT ticker, trade_date, instrument FROM fire_dated_alias WHERE owner = ?").param(owner)
                .query(rs -> {
                    var ticker = new DatedTicker(rs.getString("ticker"), LocalDate.parse(rs.getString("trade_date")));
                    result.put(ticker, rs.getString("instrument"));
                });
        return result;
    }

    String recordAlias(String owner, DatedTicker ticker, String instrument) {
        if (!MoexQuotes.isIsin(instrument)) throw new IllegalArgumentException();
        return storeIdentity(owner, ticker, instrument);
    }

    String markAmbiguous(String owner, DatedTicker ticker) {
        return storeIdentity(owner, ticker, UNRESOLVED);
    }

    private String storeIdentity(String owner, DatedTicker ticker, String instrument) {
        // Conflicting identities leave this ticker unclassified, including on subsequent offline reads.
        return jdbc.sql("""
                INSERT INTO fire_dated_alias (owner, ticker, trade_date, instrument) VALUES (?, ?, ?, ?)
                ON CONFLICT(owner, ticker, trade_date) DO UPDATE SET instrument =
                    CASE WHEN fire_dated_alias.instrument = excluded.instrument
                         THEN excluded.instrument ELSE '' END
                RETURNING instrument
                """).params(owner, ticker.ticker(), ticker.date().toString(), instrument).query(String.class).single();
    }

    Map<String, Mapping> at(String owner, LocalDate date) {
        var result = new LinkedHashMap<String, Mapping>();
        jdbc.sql("""
                SELECT m.*, coalesce(c.weights, '') AS currency_weights FROM fire_exposure_mapping m
                JOIN (SELECT instrument, max(effective) AS effective FROM fire_exposure_mapping
                      WHERE owner = ? AND effective <= ? GROUP BY instrument) latest USING (instrument, effective)
                LEFT JOIN fire_exposure_currency c ON c.owner = m.owner
                    AND c.instrument = m.instrument AND c.effective = m.effective
                WHERE m.owner = ?
                """).params(owner, date.toString(), owner).query((rs, row) -> new Mapping(
                        rs.getString("instrument"), LocalDate.parse(rs.getString("effective")), rs.getString("source"),
                        weights(rs.getString("classes"), true), currencyWeights(rs.getString("currency_weights")),
                        weights(rs.getString("factors"), false)))
                .list().forEach(mapping -> result.put(mapping.instrument(), mapping));
        return result;
    }

    @Transactional
    void save(String owner, Mapping mapping, String savedType) {
        if (!MoexQuotes.isIsin(mapping.instrument())
                || mapping.source().isBlank() || mapping.source().length() > 300
                || ((!mapping.classes().isEmpty() || !mapping.currencies().isEmpty()) && !savedType.equals("fund"))) {
            throw new IllegalArgumentException();
        }
        String classes = mapping.classText();
        String currencies = mapping.currencyText();
        String factors = mapping.factorText();
        if (!weights(classes, true).keySet().equals(mapping.classes().keySet())
                || !currencyWeights(currencies).keySet().equals(mapping.currencies().keySet())
                || !weights(factors, false).keySet().equals(mapping.factors().keySet())) {
            throw new IllegalArgumentException();
        }
        jdbc.sql("""
                INSERT INTO fire_exposure_mapping (owner, instrument, effective, source, direct, classes, factors)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(owner, instrument, effective) DO UPDATE SET source=excluded.source, direct=excluded.direct,
                    classes=excluded.classes, factors=excluded.factors
                """).params(owner, mapping.instrument(), mapping.effective().toString(), mapping.source().strip(),
                        savedType, classes, factors).update();
        jdbc.sql("""
                INSERT INTO fire_exposure_currency (owner, instrument, effective, weights)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(owner, instrument, effective) DO UPDATE SET weights = excluded.weights
                """).params(owner, mapping.instrument(), mapping.effective().toString(), currencies).update();
    }

    static Map<String, BigDecimal> currencyWeights(String text) {
        var values = weights(text, false);
        if (values.keySet().stream().anyMatch(code -> !code.matches("[A-Z]{3}"))) {
            throw new IllegalArgumentException();
        }
        return values;
    }

    static Map<String, BigDecimal> weights(String text, boolean assetClasses) {
        if (text.length() > 8000) throw new IllegalArgumentException();
        var values = new LinkedHashMap<String, BigDecimal>();
        var total = BigDecimal.ZERO;
        for (String raw : text.lines().toList()) {
            if (raw.isBlank()) continue;
            var fields = raw.split("=", -1);
            if (fields.length != 2) throw new IllegalArgumentException();
            String key = fields[0].strip();
            String percent = fields[1].strip().replace(',', '.');
            if (key.isEmpty() || key.length() > 80 || key.equalsIgnoreCase("unknown")
                    || (assetClasses && !CLASSES.contains(key)) || !percent.matches("[0-9]{1,3}([.][0-9]{1,6})?")) {
                throw new IllegalArgumentException();
            }
            var value = new BigDecimal(percent);
            if (values.putIfAbsent(key, value) != null) throw new IllegalArgumentException();
            total = total.add(value);
        }
        if (total.compareTo(BigDecimal.valueOf(100)) > 0) throw new IllegalArgumentException();
        return values;
    }

    private static String format(Map<String, BigDecimal> weights) {
        return weights.entrySet().stream().map(entry -> entry.getKey() + "=" + entry.getValue().toPlainString())
                .collect(Collectors.joining("\n"));
    }
}
