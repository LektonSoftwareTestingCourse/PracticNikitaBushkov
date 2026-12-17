package com.processing.cardmanagement.repositories;

import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.mappers.CardExpiryDateMapper;
import com.processing.cardmanagement.mappers.CardPersistenceMapperImpl;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
    CardRepositoryPersistenceAdapter.class,
    CardPersistenceMapperImpl.class,
    CardExpiryDateMapper.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CardRepositoryIT {

    private static final AtomicInteger PAN_SEQUENCE = new AtomicInteger(1);
    private static final Instant CREATED_AT = Instant.parse("2026-01-15T10:15:30Z");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES =
        new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private CardRepository repository;

    @Autowired
    private DataSource dataSource;

    private JdbcTemplate jdbc;

    @BeforeEach
    void cleanDatabase() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("TRUNCATE TABLE reservation_rollbacks, reservations, cards RESTART IDENTITY CASCADE");
    }

    @Test
    void shouldCreateAndReadCardWithoutFieldLoss() {
        Card card = newCard(uniquePan(), CardStatus.ACTIVE);

        Card saved = repository.create(card);
        Card found = repository.findByPan(saved.pan()).orElseThrow();

        assertThat(found).usingRecursiveComparison().isEqualTo(card);
    }

    @Test
    void shouldRejectSecondActiveCardWithSamePan() {
        String pan = uniquePan();
        repository.create(newCard(pan, CardStatus.ACTIVE));

        assertThatThrownBy(() -> repository.create(newCard(pan, CardStatus.ACTIVE)))
            .isInstanceOf(PanCollisionException.class);
    }

    @Test
    void shouldReusePanOfDeletedCard() {
        String pan = uniquePan();
        repository.create(newCard(pan, CardStatus.DELETED));

        assertThat(repository.findByPan(pan)).isEmpty();

        Card active = repository.create(newCard(pan, CardStatus.ACTIVE));

        assertThat(active.status()).isEqualTo(CardStatus.ACTIVE);
        assertThat(jdbc.queryForObject(
            "SELECT count(*) FROM cards WHERE pan = ?",
            Integer.class,
            pan
        )).isEqualTo(2);
    }

    private static Card newCard(String pan, CardStatus status) {
        return new Card(
            UUID.randomUUID(),
            pan,
            pan.substring(0, 6),
            "IVAN IVANOV",
            YearMonth.of(2030, 12),
            status,
            "643",
            new BigDecimal("100000"),
            new BigDecimal("1000000"),
            new BigDecimal("1000000"),
            "ISS001",
            CREATED_AT
        );
    }

    private static String uniquePan() {
        return "400000" + String.format("%010d", PAN_SEQUENCE.getAndIncrement());
    }
}
