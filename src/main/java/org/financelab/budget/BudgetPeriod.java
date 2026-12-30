package org.financelab.budget;

import java.time.Clock;
import java.time.LocalDate;
import java.time.Month;
import java.time.ZoneId;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class BudgetPeriod {
    private final YearMonth fixed;
    private final Clock clock;

    @Autowired
    BudgetPeriod(@Value("${budget.current-month:}") String fixed) {
        this(fixed, Clock.systemUTC());
    }

    BudgetPeriod(String fixed, Clock clock) {
        this.clock = clock.withZone(ZoneId.of("Europe/Moscow"));
        this.fixed = fixed.isBlank() ? null : YearMonth.parse(fixed);
    }

    YearMonth current() {
        return currentInMoscow();
    }

    YearMonth currentInMoscow() {
        return fixed == null ? YearMonth.now(clock) : fixed;
    }

    YearMonth historyPeriod(YearMonth selected) {
        YearMonth current = currentInMoscow();
        return selected.isBefore(current) ? selected : current.minusMonths(1);
    }

    LocalDate todayInMoscow() {
        return fixed == null ? LocalDate.now(clock) : fixed.atEndOfMonth();
    }

    static List<String> months() {
        Locale locale = InterfaceLanguage.current();
        return Arrays.stream(Month.values())
                .map(month -> month.getDisplayName(TextStyle.FULL_STANDALONE, locale)).toList();
    }

    static String startDate(YearMonth month) {
        Locale locale = InterfaceLanguage.current();
        String pattern = Locale.ENGLISH.equals(locale) ? "MMMM d, uuuu" : "d MMMM uuuu";
        return month.atDay(1).format(DateTimeFormatter.ofPattern(pattern, locale));
    }

    public String date(String isoDate) {
        return date(LocalDate.parse(isoDate));
    }

    public String date(LocalDate date) {
        return Locale.ENGLISH.equals(InterfaceLanguage.current())
                ? date.format(DateTimeFormatter.ofPattern("MMMM d, uuuu", Locale.ENGLISH)) : date.toString();
    }

    static String title(YearMonth month) {
        Locale locale = InterfaceLanguage.current();
        String title = month.format(DateTimeFormatter.ofPattern("LLLL uuuu", locale));
        return title.substring(0, 1).toUpperCase(locale) + title.substring(1);
    }
}
