package com.bank.pos.shared;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;

/**
 * Dual HikariCP bulkhead configuration (DESIGN.md Section 3.3):
 * - Primary live pool (max 16) serves auth (JPA), UI, telemetry, and alerts via @Primary JpaTransactionManager.
 * - Isolated batch pool (max 4) isolates overnight journal dumps via batchTransactionManager
 *   so batch transactions are atomic on pos-batch-pool and cannot starve pos-live-pool.
 */
@Configuration
public class DualDataSourceConfig {

    @Bean
    @Primary
    public DataSource dataSource(
            DataSourceProperties properties,
            ObjectProvider<JdbcConnectionDetails> connectionDetailsProvider,
            @Value("${spring.datasource.hikari.maximum-pool-size:16}") int maxPoolSize,
            @Value("${spring.datasource.hikari.minimum-idle:4}") int minIdle,
            @Value("${spring.datasource.hikari.connection-timeout:5000}") long connectionTimeoutMs,
            @Value("${spring.datasource.hikari.connection-init-sql:SET statement_timeout = '5s'; SET lock_timeout = '3s'; SET idle_in_transaction_session_timeout = '10s';}") String initSql) {
        HikariDataSource ds = buildHikari(properties, connectionDetailsProvider.getIfAvailable());
        ds.setPoolName("pos-live-pool");
        ds.setMaximumPoolSize(maxPoolSize);
        ds.setMinimumIdle(minIdle);
        ds.setConnectionTimeout(connectionTimeoutMs);
        ds.setConnectionInitSql(initSql);
        return ds;
    }

    @Bean(name = "batchDataSource")
    public DataSource batchDataSource(
            DataSourceProperties properties,
            ObjectProvider<JdbcConnectionDetails> connectionDetailsProvider,
            @Value("${app.batch-pool.maximum-pool-size:4}") int maxPoolSize,
            @Value("${app.batch-pool.minimum-idle:1}") int minIdle,
            @Value("${app.batch-pool.connection-timeout-ms:5000}") long connectionTimeoutMs) {
        HikariDataSource ds = buildHikari(properties, connectionDetailsProvider.getIfAvailable());
        ds.setPoolName("pos-batch-pool");
        ds.setMaximumPoolSize(maxPoolSize);
        ds.setMinimumIdle(minIdle);
        ds.setConnectionTimeout(connectionTimeoutMs);
        ds.setConnectionInitSql("SET statement_timeout = '30s'; SET lock_timeout = '5s'; SET idle_in_transaction_session_timeout = '60s';");
        return ds;
    }

    @Bean
    @Primary
    public JdbcTemplate jdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    @Bean(name = "batchJdbcTemplate")
    public JdbcTemplate batchJdbcTemplate(@Qualifier("batchDataSource") DataSource batchDataSource) {
        return new JdbcTemplate(batchDataSource);
    }

    @Bean
    @Primary
    public PlatformTransactionManager transactionManager(EntityManagerFactory entityManagerFactory) {
        return new JpaTransactionManager(entityManagerFactory);
    }

    @Bean(name = "batchTransactionManager")
    public PlatformTransactionManager batchTransactionManager(
            @Qualifier("batchDataSource") DataSource batchDataSource) {
        return new DataSourceTransactionManager(batchDataSource);
    }

    private static HikariDataSource buildHikari(DataSourceProperties properties, JdbcConnectionDetails details) {
        HikariDataSource ds = new HikariDataSource();
        if (details != null) {
            ds.setJdbcUrl(details.getJdbcUrl());
            ds.setUsername(details.getUsername());
            ds.setPassword(details.getPassword());
            ds.setDriverClassName(details.getDriverClassName());
        } else {
            ds.setJdbcUrl(properties.determineUrl());
            ds.setUsername(properties.determineUsername());
            ds.setPassword(properties.determinePassword());
            ds.setDriverClassName(properties.determineDriverClassName());
        }
        return ds;
    }
}
