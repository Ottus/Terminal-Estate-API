package com.bank.pos;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(IntegrationTestSupport.ContainersConfig.class)
public abstract class IntegrationTestSupport {

    @TestConfiguration(proxyBeanMethods = false)
    public static class ContainersConfig {

        public static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
                .withDatabaseName("pos_estate")
                .withUsername("flyway_migrator")
                .withPassword("test_pos_migrator_secret_123");

        static {
            POSTGRES.start();
        }

        @Bean(destroyMethod = "")
        @ServiceConnection
        public PostgreSQLContainer postgresContainer() {
            return POSTGRES;
        }
    }
}
