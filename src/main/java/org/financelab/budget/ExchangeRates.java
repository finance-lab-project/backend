package org.financelab.budget;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.List;
import javax.xml.parsers.ParserConfigurationException;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.xml.sax.SAXException;

@Service
class ExchangeRates {
    static final List<String> FOREIGN = List.of("USD", "EUR");
    private static final DateTimeFormatter SAVED_TIME = new DateTimeFormatterBuilder().appendInstant(9).toFormatter();
    private final JdbcClient jdbc;
    private final boolean demo;
    private final CbrRateProvider cbr;
    private final TransactionTemplate transactions;

    record Rate(BigDecimal rublesPerUnit, LocalDate effectiveDate, String source) {
        BigDecimal convert(BigDecimal value) {
            return value.multiply(rublesPerUnit);
        }

        public String details() {
            return rublesPerUnit.stripTrailingZeros().toPlainString() + " ₽ · " + source + " · " + effectiveDate;
        }
    }

    record Publication(LocalDate date, BigDecimal usd, BigDecimal eur) {}
    record Refresh(LocalDate effectiveDate, Instant time) {}
    record Part(String currency, BigDecimal amount, Rate rate) {
        BigDecimal rubles() {
            if (amount.signum() == 0) return BigDecimal.ZERO;
            return rate == null ? null : rate.convert(amount);
        }
    }

    ExchangeRates(JdbcClient jdbc, Environment environment, CbrRateProvider cbr, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.cbr = cbr;
        this.transactions = transactions;
        this.demo = environment.acceptsProfiles(Profiles.of("demo", "fixture"));
    }

    String source() { return demo ? "Синтетические данные ЦБ РФ" : "ЦБ РФ"; }

    Rate applicable(String currency, LocalDate date) {
        if ("RUB".equals(currency)) return new Rate(BigDecimal.ONE, date, "RUB");
        if (!FOREIGN.contains(currency)) return null;
        if (demo) {
            Publication publication = synthetic(date);
            return publication == null ? null : new Rate(
                    "USD".equals(currency) ? publication.usd() : publication.eur(), publication.date(), source());
        }
        return jdbc.sql("SELECT * FROM fx_publication WHERE effective_date <= ? ORDER BY effective_date DESC LIMIT 1")
                .param(date.toString()).query((rs, i) -> new Rate(new BigDecimal(rs.getString(currency)),
                        LocalDate.parse(rs.getString("effective_date")), source())).optional().orElse(null);
    }

    Refresh lastSuccess() {
        return jdbc.sql("SELECT effective_date, refreshed_at FROM fx_refresh ORDER BY refreshed_at DESC LIMIT 1")
                .query((rs, i) -> new Refresh(LocalDate.parse(rs.getString(1)), Instant.parse(rs.getString(2))))
                .optional().orElse(null);
    }

    public boolean refresh(LocalDate date, Clock clock) {
        Publication publication;
        try {
            publication = demo ? synthetic(date) : cbr.fetch(date);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException | SAXException | ParserConfigurationException | RuntimeException unavailable) {
            return false;
        }
        if (publication == null || publication.date().isAfter(date)) return false;
        try {
            transactions.executeWithoutResult(status -> save(date, publication, clock.instant()));
            return true;
        } catch (DataAccessException | TransactionException failed) {
            return false;
        }
    }

    private void save(LocalDate date, Publication publication, Instant refreshedAt) {
        jdbc.sql("""
                INSERT INTO fx_publication VALUES (?, ?, ?)
                ON CONFLICT (effective_date) DO UPDATE SET usd = excluded.usd, eur = excluded.eur
                """).params(publication.date().toString(), publication.usd().toPlainString(), publication.eur().toPlainString()).update();
        jdbc.sql("""
                INSERT INTO fx_refresh VALUES (?, ?, ?)
                ON CONFLICT (requested_date) DO UPDATE SET effective_date = excluded.effective_date,
                    refreshed_at = excluded.refreshed_at
                """).params(date.toString(), publication.date().toString(), SAVED_TIME.format(refreshedAt)).update();
    }

    private static Publication synthetic(LocalDate date) {
        LocalDate first = LocalDate.of(2026, 11, 27);
        LocalDate second = LocalDate.of(2026, 12, 1);
        if (date.isBefore(first)) return null;
        return date.isBefore(second)
                ? new Publication(first, new BigDecimal("90"), new BigDecimal("100"))
                : new Publication(second, new BigDecimal("95"), new BigDecimal("105"));
    }

    static BigDecimal decimal(String input, int scale) {
        String value = input.strip().replace(',', '.');
        if (!value.matches("[0-9]{1,18}(\\.[0-9]+)?")) throw new IllegalArgumentException(InterfaceLanguage.text("fx.invalid-amount"));
        BigDecimal parsed = new BigDecimal(value);
        if (parsed.scale() > scale) throw new IllegalArgumentException(InterfaceLanguage.text("fx.scale"));
        return parsed;
    }

    static BigDecimal amount(String input) {
        String raw = input.strip().replace('−', '-');
        return raw.startsWith("-") ? decimal(raw.substring(1), 2).negate() : decimal(raw, 2);
    }

    static BigDecimal money(BigDecimal value) { return value.setScale(2, RoundingMode.HALF_UP); }
}
