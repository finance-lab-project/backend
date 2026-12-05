package org.financelab.budget;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class ExposureMappingsTest {
    @TempDir Path directory;
    private final LocalDate first = LocalDate.of(2026, 11, 25);
    private final String fund = "XX0000000033";
    private ExposureMappings mappings;

    private DriverManagerDataSource database() {
        return new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("exposures.sqlite"));
    }

    @BeforeEach
    void createSchema() {
        var database = database();
        new ResourceDatabasePopulator(new ClassPathResource("sql/init/schema.sql")).execute(database);
        mappings = new ExposureMappings(JdbcClient.create(database));
    }

    @Test
    void datedDisclosuresRemainPrivateAndKeepPartialDimensionsIndependent() {
        var initial = new ExposureMappings.Mapping(fund, first, "Initial factsheet",
                ExposureMappings.weights("equity=60", true), ExposureMappings.currencyWeights("USD=80"),
                ExposureMappings.weights("Energy=90", false));
        var revised = new ExposureMappings.Mapping(fund, first.plusDays(3), "Revised factsheet",
                Map.of("bond", BigDecimal.TEN), Map.of(), Map.of());
        mappings.save("first", initial, "fund");
        mappings.save("first", revised, "fund");
        var reopened = new ExposureMappings(JdbcClient.create(database()));
        assertThat(reopened.at("first", first.minusDays(1))).isEmpty();
        assertThat(reopened.at("first", first.plusDays(2))).containsOnlyKeys(fund).containsEntry(fund, initial);
        assertThat(reopened.at("first", first.plusDays(3))).containsEntry(fund, revised);
        assertThat(reopened.at("second", first.plusDays(3))).isEmpty();
    }

    @Test
    void rejectsRawDisclosureIdsAndInvalidWeightsInEachDimension() {
        assertThatIllegalArgumentException().isThrownBy(() -> mappings.save("first",
                new ExposureMappings.Mapping("DEMOF", first, "Factsheet", Map.of(), Map.of(), Map.of()), "fund"));
        assertThatIllegalArgumentException().isThrownBy(() -> ExposureMappings.weights("bond=-1", true));
        assertThatIllegalArgumentException().isThrownBy(() -> ExposureMappings.weights("Energy=30\nEnergy=20", false));
        assertThatIllegalArgumentException().isThrownBy(() -> ExposureMappings.currencyWeights("USD=80\nEUR=21"));
        assertThat(mappings.at("first", first)).isEmpty();
    }

    @Test
    void rejectsInvalidDimensionsBeforeOverwritingADisclosure() {
        var initial = new ExposureMappings.Mapping(fund, first, "Factsheet",
                Map.of("bond", BigDecimal.TEN), Map.of("USD", BigDecimal.TEN), Map.of("Energy", BigDecimal.TEN));
        mappings.save("first", initial, "fund");

        assertThatIllegalArgumentException().isThrownBy(() -> mappings.save("first",
                new ExposureMappings.Mapping(fund, first, "Invalid classes",
                        Map.of("bond", BigDecimal.ONE.negate()), initial.currencies(), initial.factors()), "fund"));
        assertThatIllegalArgumentException().isThrownBy(() -> mappings.save("first",
                new ExposureMappings.Mapping(fund, first, "Invalid currencies", initial.classes(),
                        Map.of("USD", BigDecimal.valueOf(80), "EUR", BigDecimal.valueOf(21)), initial.factors()), "fund"));
        assertThatIllegalArgumentException().isThrownBy(() -> mappings.save("first",
                new ExposureMappings.Mapping(fund, first, "Invalid factors", initial.classes(),
                        initial.currencies(), Map.of("Energy", BigDecimal.valueOf(101))), "fund"));

        assertThat(mappings.at("first", first)).containsExactlyEntriesOf(Map.of(fund, initial));
    }

    @Test
    void positionsUsePersistedAliasOnlyForItsOwnerAndTradeDate() {
        String label = "legacy";
        LocalDate later = first.plusDays(1);
        LocalDate valuationDate = later.plusDays(2);
        var mappedTrade = new InvestmentLedger.Entry(1, first.toString(), InvestmentLedger.Type.BUY,
                label, "1", "40", "", "RUB", "");
        var unmappedTrade = new InvestmentLedger.Entry(2, later.toString(), InvestmentLedger.Type.BUY,
                label, "2", "40", "", "RUB", "");
        mappings.recordAlias("first", new ExposureMappings.DatedTicker("LEGACY", first), fund);

        var reopened = new ExposureMappings(JdbcClient.create(database()));
        var valuations = new MarketValuations(true, new StandardEnvironment(), null);
        var trades = List.of(mappedTrade, unmappedTrade);
        var firstIdentity = valuations.identities("first", reopened);
        var firstPositions = valuations.identifiedPositions(trades, valuationDate, firstIdentity,
                id -> valuations.verifiedQuote(id, valuationDate, firstIdentity));

        assertThat(firstPositions).hasSize(2);
        var priced = firstPositions.getFirst();
        assertThat(priced.instrument()).isEqualTo(fund);
        assertThat(priced.units()).isEqualTo("1");
        assertThat(priced.value()).isEqualTo("40");
        assertThat(priced.currency()).isEqualTo("RUB");
        var unpriced = firstPositions.getLast();
        assertThat(unpriced.instrument()).isEqualTo("LEGACY");
        assertThat(unpriced.units()).isEqualTo("2");
        assertThat(unpriced.value()).isNull();

        var secondIdentity = valuations.identities("second", reopened);
        var secondPositions = valuations.identifiedPositions(List.of(mappedTrade), valuationDate, secondIdentity,
                id -> valuations.verifiedQuote(id, valuationDate, secondIdentity));
        assertThat(secondPositions).singleElement().satisfies(position -> {
            assertThat(position.instrument()).isEqualTo("LEGACY");
            assertThat(position.units()).isEqualTo("1");
            assertThat(position.value()).isNull();
        });
        assertThat(trades).extracting(InvestmentLedger.Entry::instrument).containsExactly(label, label);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DEMOF", "XX0000000033"})
    void conflictingTickerIdentityStaysUnresolvedForExactlyOneOwnerAndDate(String symbol) {
        var ticker = new ExposureMappings.DatedTicker(symbol, first);
        var later = new ExposureMappings.DatedTicker(symbol, first.plusDays(1));
        String other = "XX0000000025";
        assertThat(mappings.recordAlias("first", ticker, fund)).isEqualTo(fund);
        assertThat(mappings.recordAlias("first", ticker, fund)).isEqualTo(fund);
        assertThatIllegalArgumentException().isThrownBy(() -> mappings.recordAlias("first", ticker, "DEMO"));
        assertThat(mappings.aliases("first")).containsEntry(ticker, fund);
        mappings.recordAlias("first", later, other);
        assertThat(mappings.aliases("second")).isEmpty();
        assertThat(mappings.recordAlias("first", ticker, other)).isEqualTo(ExposureMappings.UNRESOLVED);
        var reopened = new ExposureMappings(JdbcClient.create(database()));
        assertThat(reopened.aliases("first")).containsExactlyInAnyOrderEntriesOf(Map.of(ticker, ExposureMappings.UNRESOLVED, later, other));
        assertThat(reopened.recordAlias("first", ticker, fund)).isEqualTo(ExposureMappings.UNRESOLVED);
        assertThat(reopened.recordAlias("second", ticker, fund)).isEqualTo(fund);
        assertThat(reopened.markAmbiguous("first", later)).isEqualTo(ExposureMappings.UNRESOLVED);
        assertThat(reopened.recordAlias("first", later, other)).isEqualTo(ExposureMappings.UNRESOLVED);
    }
}
