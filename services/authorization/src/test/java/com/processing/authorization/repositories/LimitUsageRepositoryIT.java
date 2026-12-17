package com.processing.authorization.repositories;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LimitUsageRepositoryIT {

    private static final LocalDate USAGE_DATE = LocalDate.of(2026, 11, 30);
    private static final AtomicInteger PAN_SEQUENCE = new AtomicInteger(1);
    private static final BigDecimal DAILY_LIMIT = new BigDecimal("5000.00");
    private static final BigDecimal MONTHLY_LIMIT = new BigDecimal("10000.00");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES =
        new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private LimitUsageRepository repository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private DataSource dataSource;

    private JdbcTemplate jdbc;
    private String pan;

    @BeforeEach
    void cleanDatabase() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("TRUNCATE TABLE limit_usage RESTART IDENTITY CASCADE");
        pan = "400000" + String.format("%010d", PAN_SEQUENCE.getAndIncrement());
    }

    @Test
    void shouldCreateUsageOnFirstUpsert() {
        int updated = upsert(pan, new BigDecimal("1000.00"));

        assertThat(updated).isEqualTo(1);
        assertThat(rowCount()).isEqualTo(1);
        assertThat(amount("daily_amount")).isEqualByComparingTo("1000.00");
        assertThat(amount("monthly_amount")).isEqualByComparingTo("1000.00");
    }

    @Test
    void shouldAccumulateUsageOnRepeatedUpsertWithoutCreatingDuplicate() {
        assertThat(upsert(pan, new BigDecimal("1000.00"))).isEqualTo(1);
        assertThat(upsert(pan, new BigDecimal("500.00"))).isEqualTo(1);

        assertThat(rowCount()).isEqualTo(1);
        assertThat(amount("daily_amount")).isEqualByComparingTo("1500.00");
        assertThat(amount("monthly_amount")).isEqualByComparingTo("1500.00");
    }

    @Test
    void shouldNotUpdateWhenDailyLimitWouldBeExceeded() {
        assertThat(upsert(pan, new BigDecimal("1000.00"))).isEqualTo(1);

        int updated = upsert(pan, new BigDecimal("4001.00"));

        assertThat(updated).isZero();
        assertThat(rowCount()).isEqualTo(1);
        assertThat(amount("daily_amount")).isEqualByComparingTo("1000.00");
        assertThat(amount("monthly_amount")).isEqualByComparingTo("1000.00");
    }

    private int upsert(String pan, BigDecimal amount) {
        Integer updated = new TransactionTemplate(transactionManager).execute(status ->
            repository.upsertLimitUsage(pan, USAGE_DATE, amount, DAILY_LIMIT, MONTHLY_LIMIT)
        );
        return updated == null ? 0 : updated;
    }

    private int rowCount() {
        return jdbc.queryForObject(
            "SELECT count(*) FROM limit_usage WHERE pan = ? AND usage_date = ?",
            Integer.class,
            pan,
            USAGE_DATE
        );
    }

    private BigDecimal amount(String column) {
        return jdbc.queryForObject(
            "SELECT " + column + " FROM limit_usage WHERE pan = ? AND usage_date = ?",
            BigDecimal.class,
            pan,
            USAGE_DATE
        );
    }
}
