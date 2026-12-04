package org.financelab.budget;

import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.ApplicationDataSourceScriptDatabaseInitializer;
import org.springframework.boot.sql.autoconfigure.init.SqlInitializationProperties;
import org.springframework.boot.sql.init.dependency.DatabaseInitializationDependencyConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration(proxyBeanMethods = false)
@Profile("!fixture")
@EnableConfigurationProperties(SqlInitializationProperties.class)
@Import(DatabaseInitializationDependencyConfigurer.class)
class PilotDatabaseConfiguration {
    @Bean
    ApplicationDataSourceScriptDatabaseInitializer pilotDatabaseInitializer(DataSource dataSource,
            SqlInitializationProperties settings, @Value("${budget.pilot-username}") String login) {
        // These reads precede both schema and data scripts, including backfills on existing databases.
        var jdbc = JdbcClient.create(dataSource);
        boolean hasAccountsTable = jdbc.sql(
                "SELECT 1 FROM sqlite_schema WHERE type = 'table' AND name = 'registered_account'")
                .query(Integer.class).optional().isPresent();
        if (hasAccountsTable && jdbc.sql("SELECT 1 FROM registered_account WHERE username = ?")
                .param(RegisteredAccounts.normalize(login)).query(Integer.class).optional().isPresent()) {
            throw new IllegalArgumentException("The configured pilot username belongs to a registered account. "
                    + "Choose an unused budget.pilot-username and restart.");
        }
        return new ApplicationDataSourceScriptDatabaseInitializer(dataSource, settings);
    }
}
