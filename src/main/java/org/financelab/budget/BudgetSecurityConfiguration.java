package org.financelab.budget;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration
class BudgetSecurityConfiguration {
    @Bean
    @Profile("!fixture")
    @DependsOnDatabaseInitialization
    UserDetailsService pilotOwner(@Value("${budget.pilot-password-hash}") String hash,
                                  @Value("${budget.pilot-username}") String login,
                                  JdbcClient jdbc, PlatformTransactionManager transactions) {
        if (!hash.matches("\\$2[aby]\\$(?:1[0-9]|2[0-9]|3[01])\\$[./A-Za-z0-9]{53}")) {
            throw new IllegalArgumentException("Supply a bcrypt pilot password hash with cost 10 or higher.");
        }
        if (login.isBlank()) {
            throw new IllegalArgumentException("Supply a nonempty pilot username.");
        }
        PilotOwnerMigration.migrate(jdbc, transactions);
        return username -> {
            if (!login.equalsIgnoreCase(username)) {
                throw new UsernameNotFoundException("Unknown pilot username.");
            }
            return new PilotIdentity(login, "{bcrypt}" + hash);
        };
    }

    @Bean
    SecurityFilterChain budgetAccess(HttpSecurity http) throws Exception {
        return http.authorizeHttpRequests(access -> access
                        .requestMatchers("/budget.css", "/month.js", "/error", "/privacy").permitAll()
                        .requestMatchers(HttpMethod.GET, "/", "/demo").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/", "/demo").permitAll()
                        .requestMatchers("/demo", "/demo/**").denyAll()
                        .anyRequest().hasRole("OWNER"))
                .formLogin(login -> login.loginPage("/login")
                        .defaultSuccessUrl("/", true).permitAll())
                .logout(logout -> logout.logoutSuccessUrl("/login"))
                .build();
    }
}
