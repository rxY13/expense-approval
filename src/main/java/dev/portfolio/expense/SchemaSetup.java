package dev.portfolio.expense;

import javax.sql.DataSource;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class SchemaSetup implements InitializingBean {
    private final DataSource source;
    private final TransactionTemplate tx;

    SchemaSetup(DataSource source, TransactionTemplate tx) {
        this.source = source;
        this.tx = new TransactionTemplate(tx.getTransactionManager());
        this.tx.setIsolationLevel(TransactionTemplate.ISOLATION_READ_COMMITTED);
    }

    private boolean hasConstraint(JdbcTemplate db, String table, String constraint) {
        return db.queryForObject("""
            SELECT count(*) FROM information_schema.table_constraints
            WHERE table_schema=current_schema AND lower(table_name)=? AND lower(constraint_name)=?
            """, Integer.class, table, constraint) > 0;
    }

    @Override
    public void afterPropertiesSet() throws Exception {
        boolean postgres;
        try (var connection = source.getConnection()) {
            postgres = "PostgreSQL".equals(connection.getMetaData().getDatabaseProductName());
        }
        tx.executeWithoutResult(status -> {
            var db = new JdbcTemplate(source);
            if (postgres) {
                db.execute("SELECT pg_advisory_xact_lock(617329102)");
            }
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
            if (!hasConstraint(db, "expense", "description_present")) {
                db.execute("""
                    ALTER TABLE expense ADD CONSTRAINT description_present
                    CHECK (CHAR_LENGTH(TRIM(description)) > 0)
                    """);
            }
            if (!hasConstraint(db, "expense_action", "valid_transition")) {
                new ResourceDatabasePopulator(new ClassPathResource("transition.sql")).execute(source);
            }
            // Replace the original four-operation check only after its replacement is installed.
            var legacy = db.queryForList("""
                SELECT t.constraint_name FROM information_schema.table_constraints t
                JOIN information_schema.check_constraints c
                  ON c.constraint_schema=t.constraint_schema AND c.constraint_name=t.constraint_name
                WHERE t.table_schema=current_schema AND lower(t.table_name)='expense_action'
                AND (t.constraint_name='expense_action_operation_check'
                     OR t.constraint_name LIKE 'CONSTRAINT%')
                AND upper(c.check_clause) LIKE '%OPERATION%' AND c.check_clause LIKE '%APPROVE%'
                AND c.check_clause LIKE '%CREATE%' AND c.check_clause NOT LIKE '%WITHDRAW%'
                """, String.class);
            for (String name : legacy) {
                if (name.matches("expense_action_operation_check|CONSTRAINT_[A-F0-9]+")) {
                    db.execute("ALTER TABLE expense_action DROP CONSTRAINT " + name);
                }
            }
        });
    }
}
