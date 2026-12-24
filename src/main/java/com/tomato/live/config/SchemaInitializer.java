package com.tomato.live.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;

/**
 * Runs idempotent SQL schema (CREATE TABLE/INDEX IF NOT EXISTS) on startup.
 * Avoids Flyway advisory-lock issues with Neon PgBouncer transaction poolers.
 */
@Component
@Order(1)
public class SchemaInitializer implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(SchemaInitializer.class);
    private final DataSource dataSource;

    public SchemaInitializer(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        ResourceDatabasePopulator populator = new ResourceDatabasePopulator();
        populator.addScript(new ClassPathResource("db/V1__init.sql"));
        populator.setSeparator(";");
        populator.setCommentPrefix("--");

        // Retry briefly in case Neon serverless Postgres is waking from scale-to-zero
        int maxAttempts = 5;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                populator.execute(dataSource);
                log.info("Database schema verified successfully (attempt {})", attempt);
                return;
            } catch (Exception ex) {
                log.warn("Schema init attempt {}/{} failed: {}", attempt, maxAttempts, ex.getMessage());
                if (attempt == maxAttempts) {
                    throw ex;
                }
                Thread.sleep(2000L * attempt);
            }
        }
    }
}
