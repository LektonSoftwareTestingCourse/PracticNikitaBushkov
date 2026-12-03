package com.processing.transactionlogger.listener;

import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import com.processing.transactionlogger.config.RabbitMQConfig;
import com.processing.transactionlogger.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.SimpleMessageConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class TransactionLoggerDlqIT {

    private static final AtomicInteger RRN_SEQUENCE = new AtomicInteger(1);
    private static final AtomicInteger STAN_SEQUENCE = new AtomicInteger(100000);
    private static final AtomicInteger PAN_SEQUENCE = new AtomicInteger(1);
    private static final String POISON_BODY = "{\"broken\":";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES =
        new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection
    static final RabbitMQContainer RABBIT =
        new RabbitMQContainer("rabbitmq:3.13-management");

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Autowired
    private AmqpAdmin amqpAdmin;

    @Autowired
    private TransactionRepository transactionRepository;

    @Autowired
    private DataSource dataSource;

    @BeforeEach
    void cleanState() {
        new JdbcTemplate(dataSource).execute("TRUNCATE TABLE transactions");
        amqpAdmin.purgeQueue(RabbitMQConfig.QUEUE, true);
        amqpAdmin.purgeQueue(RabbitMQConfig.DLQ_QUEUE, true);
    }

    @Test
    void shouldMovePoisonMessageToDlqAndContinueWithValidMessage() {
        rabbitTemplate.send(
            RabbitMQConfig.EXCHANGE,
            RabbitMQConfig.ROUTING_KEY,
            new Message(POISON_BODY.getBytes(StandardCharsets.UTF_8))
        );

        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100))
            .untilAsserted(() -> assertThat(queueSize(RabbitMQConfig.DLQ_QUEUE)).isEqualTo(1));

        Message deadMessage = rabbitTemplate.receive(RabbitMQConfig.DLQ_QUEUE, 2000);
        assertThat(deadMessage).isNotNull();
        assertThat(new String(deadMessage.getBody(), StandardCharsets.UTF_8)).isEqualTo(POISON_BODY);
        assertThat(queueSize(RabbitMQConfig.QUEUE)).isZero();

        TransactionRequest valid = validRequest();
        rabbitTemplate.convertAndSend(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, valid);

        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100))
            .untilAsserted(() -> assertThat(transactionRepository.findById(valid.id()))
                .hasValueSatisfying(transaction ->
                    assertThat(transaction.getStatus()).isEqualTo(TransactionStatus.APPROVED)));
    }

    private int queueSize(String queue) {
        return (int) amqpAdmin.getQueueInfo(queue).getMessageCount();
    }

    private static TransactionRequest validRequest() {
        String rrn = String.format("%012d", RRN_SEQUENCE.getAndIncrement());
        String stan = String.format("%06d", STAN_SEQUENCE.getAndIncrement());
        String pan = "400000" + String.format("%010d", PAN_SEQUENCE.getAndIncrement());
        Instant now = Instant.now();
        return new TransactionRequest(
            UUID.randomUUID(),
            "0100",
            stan,
            rrn,
            pan,
            "000000",
            new BigDecimal("100"),
            "643",
            "TERM0001",
            "POS",
            "MERCH0000000001",
            "5045",
            "ACQ001",
            "ISS001",
            new BigDecimal("1"),
            TransactionStatus.APPROVED,
            null,
            "AUTH01",
            10,
            now,
            now
        );
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class DlqTopology {
        @Bean
        SimpleMessageConverter simpleMessageConverter() {
            SimpleMessageConverter converter = new SimpleMessageConverter();
            converter.setAllowedListPatterns(List.of(
                "java.*",
                "com.processing.common.dto.transactionlogger.*"
            ));
            return converter;
        }

        @Bean
        DirectExchange smpTransactionsDlx() {
            return new DirectExchange(RabbitMQConfig.DLX_EXCHANGE, true, false);
        }

        @Bean
        Queue transactionLogDlq() {
            return QueueBuilder.durable(RabbitMQConfig.DLQ_QUEUE)
                .ttl(60_000)
                .build();
        }

        @Bean
        Binding dlqBinding(DirectExchange smpTransactionsDlx, Queue transactionLogDlq) {
            return BindingBuilder.bind(transactionLogDlq)
                .to(smpTransactionsDlx)
                .with(RabbitMQConfig.DLQ_ROUTING_KEY);
        }
    }
}
