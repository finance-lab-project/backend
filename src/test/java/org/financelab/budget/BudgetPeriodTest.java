package org.financelab.budget;

import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.ui.ExtendedModelMap;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BudgetPeriodTest {
    private static final Clock BOUNDARY = Clock.fixed(Instant.parse("2026-12-31T22:00:00Z"), ZoneOffset.UTC);

    @Test
    void settingsReadsAndSavesJanuaryEvenWhenUtcIsStillInDecember() {
        var period = new BudgetPeriod("", BOUNDARY);
        var january = YearMonth.of(2027, 1);
        var store = mock(PlanStore.class);
        Principal owner = () -> "owner-a";
        var draft = PlanDraft.empty();
        when(store.read("owner-a", january)).thenReturn(new PlanStore.Settings(3, draft));
        var settings = new SettingsController(store, period, new ObjectMapper());
        var model = new ExtendedModelMap();
        assertThat(settings.settings(owner, model)).isEqualTo("settings");
        assertThat(model.get("period")).isEqualTo("2027-01");
        // Simulate an optimistic-lock failure after the controller has chosen the save period.
        settings.save(owner, new SettingsController.Save("2027-01", 3, draft), null, null);
        verify(store).save(eq("owner-a"), eq(january), eq(3L), any());
    }

    @Test
    void fixedPlanningMonthStillOverridesTheClock() {
        var period = new BudgetPeriod("2020-02", BOUNDARY);
        assertThat(period.current()).isEqualTo(YearMonth.of(2020, 2));
        assertThat(period.currentInMoscow()).isEqualTo(period.current());
        assertThat(period.todayInMoscow()).isEqualTo(period.current().atEndOfMonth());
    }
}
