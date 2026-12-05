package org.financelab.budget;

import java.io.IOException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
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
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
class BudgetSecurityConfiguration {
    @Bean
    @Profile("!fixture")
    @DependsOnDatabaseInitialization
    UserDetailsService pilotOwner(@Value("${budget.pilot-password-hash}") String hash,
                                  @Value("${budget.pilot-username}") String login,
                                  JdbcClient jdbc, PlatformTransactionManager transactions,
                                  RegisteredAccounts accounts) {
        if (!hash.matches("\\$2[aby]\\$(?:1[0-9]|2[0-9]|3[01])\\$[./A-Za-z0-9]{53}")) {
            throw new IllegalArgumentException("Supply a bcrypt pilot password hash with cost 10 or higher.");
        }
        if (login.isBlank()) {
            throw new IllegalArgumentException("Supply a nonempty pilot username.");
        }
        PilotOwnerMigration.migrate(jdbc, transactions);
        String pilotUsername = RegisteredAccounts.normalize(login);
        return username -> {
            if (pilotUsername.equals(RegisteredAccounts.normalize(username))) {
                return new PilotIdentity(login, "{bcrypt}" + hash);
            }
            return accounts.find(username)
                    .orElseThrow(() -> new UsernameNotFoundException("Unknown username."));
        };
    }

    @Bean
    SecurityFilterChain budgetAccess(HttpSecurity http, RegisteredAccounts accounts) throws Exception {
        return http.authorizeHttpRequests(access -> access
                        .requestMatchers("/budget.css", "/month.js", "/error", "/privacy", "/register", "/recover",
                                "/favicon.svg", "/robots.txt").permitAll()
                        .requestMatchers(HttpMethod.POST, "/language").permitAll()
                        .requestMatchers(HttpMethod.GET, "/", "/demo", "/guide", "/project").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/", "/demo", "/guide", "/project").permitAll()
                        .requestMatchers("/demo", "/demo/**").denyAll()
                        .anyRequest().hasRole("OWNER"))
                .addFilterBefore(new AccountSessionFilter(accounts), CsrfFilter.class)
                .formLogin(login -> login.loginPage("/login")
                        .defaultSuccessUrl("/", true).permitAll())
                .logout(logout -> logout.logoutSuccessUrl("/login"))
                .build();
    }

    private static final class AccountSessionFilter extends OncePerRequestFilter {
        private final RegisteredAccounts accounts;
        private final SecurityContextLogoutHandler logout = new SecurityContextLogoutHandler();

        AccountSessionFilter(RegisteredAccounts accounts) {
            this.accounts = accounts;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            var authentication = SecurityContextHolder.getContext().getAuthentication();
            if (authentication != null
                    && authentication.getPrincipal() instanceof RegisteredAccounts.Identity identity
                    && !accounts.current(identity)) {
                logout.logout(request, response, authentication);
            }
            chain.doFilter(request, response);
        }
    }
}
