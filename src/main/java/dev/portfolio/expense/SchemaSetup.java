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
        });
    }
}
