package org.financelab.budget;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

final class PilotOwnerMigration {
    private static final List<String> TABLES = List.of(
            "category_month", "month_actuals", "month_figure_recording",
            "planning_settings", "planning_category", "investment_account",
            "fire_goal", "cash_reconciliation", "cash_movement");

    private PilotOwnerMigration() {}

    static void migrate(JdbcClient jdbc, PlatformTransactionManager transactions) {
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            // The composite foreign keys include owner on both parent and child rows.
            jdbc.sql("PRAGMA defer_foreign_keys = ON").update();
            for (String table : TABLES) {
                jdbc.sql("UPDATE " + table + " SET owner = ? WHERE owner = ?")
                        .params(PilotIdentity.ID, PilotIdentity.LEGACY_LOGIN).update();
            }
        });
    }
}
