package com.processing.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Date;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static com.github.tomakehurst.wiremock.client.WireMock.configureFor;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.reset;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
class TransactionChainIT {

    private static final String DB_NAME = "smp_db";
    private static final String DB_USER = "smp_user";
    private static final String DB_PASSWORD = "smp_password";
    private static final String RABBIT_USER = "guest";
    private static final String RABBIT_PASSWORD = "guest";
    private static final String JRE_IMAGE = "eclipse-temurin:21-jre-alpine";
    private static final String SERVICE_JAR_VERSION = System.getProperty("serviceJarVersion");
    private static final Network NETWORK = Network.newNetwork();
    private static final AtomicInteger STAN_SEQUENCE = new AtomicInteger(100000);
    private static final RestClient HTTP = RestClient.create();

    private static JdbcTemplate db;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
        .withDatabaseName(DB_NAME)
        .withUsername(DB_USER)
        .withPassword(DB_PASSWORD)
        .withNetwork(NETWORK)
        .withNetworkAliases("postgres");

    @Container
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3.13-management")
        .withNetwork(NETWORK)
        .withNetworkAliases("rabbit");

    @Container
    static final GenericContainer<?> WIREMOCK = new GenericContainer<>("wiremock/wiremock:3.9.1")
        .withNetwork(NETWORK)
        .withNetworkAliases("wiremock")
        .withExposedPorts(8080)
        .waitingFor(Wait.forHttp("/__admin/mappings").forStatusCode(200));

    @Container
    static final GenericContainer<?> CARDS = service("card-management")
        .withEnv("METRICS_SCHEDULER_ENABLED", "false")
        .dependsOn(POSTGRES, RABBIT);

    @Container
    static final GenericContainer<?> AUTHORIZATION = service("authorization")
        .withEnv("CARD_MGMT_URL", "http://card-management:8080")
        .withEnv("BIN_LOOKUP_URL", "http://wiremock:8080")
        .dependsOn(CARDS, POSTGRES, WIREMOCK);

    @Container
    static final GenericContainer<?> LOGGER = service("transaction-logger")
        .withEnv("SPRING_AMQP_DESERIALIZATION_TRUST_ALL", "true")
        .dependsOn(POSTGRES, RABBIT);

    @Container
    static final GenericContainer<?> SWITCH = service("switch")
        .withEnv("AUTH_URL", "http://authorization:8080")
        .withEnv("LOGGER_URL", "http://transaction-logger:8080")
        .withEnv("MERCHANT_URL", "http://wiremock:8080")
        .dependsOn(AUTHORIZATION, LOGGER, WIREMOCK);

    @BeforeAll
    static void setUp() {
        configureFor(WIREMOCK.getHost(), WIREMOCK.getMappedPort(8080));
        db = new JdbcTemplate(new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(),
            POSTGRES.getUsername(),
            POSTGRES.getPassword()
        ));
    }

    @BeforeEach
    void prepareDataAndStubs() {
        reset();
        stubBinLookup();
        stubMerchantFee();

        db.execute("TRUNCATE TABLE reservation_rollbacks, reservations, cards, "
            + "limit_usage, transactions, outbox_event RESTART IDENTITY CASCADE");
    }

    @Test
    void shouldPassTransactionThroughServiceChainAndLeaveTracesInDatabases() {
        String pan = createCard();
        Instant transmissionDateTime = Instant.now();
        String stan = String.format("%06d", STAN_SEQUENCE.getAndIncrement());

        JsonNode response = HTTP.post()
            .uri(url(SWITCH) + "/api/internal/route")
            .contentType(MediaType.APPLICATION_JSON)
            .body(transactionRequest(pan, stan, transmissionDateTime))
            .retrieve()
            .body(JsonNode.class);

        assertThat(response).isNotNull();
        assertThat(response.path("status").asText()).isEqualTo("APPROVED");
        String rrn = response.path("rrn").asText();
        assertThat(rrn).isNotBlank();

        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100))
            .untilAsserted(() -> assertThat(count(
                "SELECT count(*) FROM transactions WHERE rrn = ? AND status = 'APPROVED'",
                rrn
            )).isEqualTo(1));

        LocalDate usageDate = LocalDate.ofInstant(transmissionDateTime, ZoneOffset.UTC);
        assertThat(decimal(
            "SELECT daily_amount FROM limit_usage WHERE pan = ? AND usage_date = ?",
            pan,
            Date.valueOf(usageDate)
        )).isEqualByComparingTo("1000.00");

        assertThat(count(
            "SELECT count(*) FROM reservations WHERE rrn = ? AND pan = ? AND status = 'RESERVED'",
            rrn,
            pan
        )).isEqualTo(1);
        assertThat(decimal(
            "SELECT available_balance FROM cards WHERE pan = ?",
            pan
        )).isEqualByComparingTo("999000");

        verify(getRequestedFor(urlPathEqualTo("/api/bin/400000")));
        verify(postRequestedFor(urlPathEqualTo("/api/simulator/merchant/fee")));
    }

    private static void stubBinLookup() {
        stubFor(get(urlPathEqualTo("/api/bin/400000"))
            .willReturn(okJson("""
                {"bin":"400000","issuerId":"ISS001","issuerName":"Test Issuer"}
                """)));
    }

    private static void stubMerchantFee() {
        stubFor(post(urlPathEqualTo("/api/simulator/merchant/fee"))
            .willReturn(okJson("""
                {"acquirerFee":25}
                """)));
    }

    private static String createCard() {
        JsonNode card = HTTP.post()
            .uri(url(CARDS) + "/api/cards")
            .contentType(MediaType.APPLICATION_JSON)
            .body(Map.of(
                "bin", "400000",
                "cardholderName", "IVAN IVANOV",
                "currencyCode", "643",
                "dailyLimit", 100000,
                "monthlyLimit", 1000000,
                "initialBalance", 1000000
            ))
            .retrieve()
            .body(JsonNode.class);

        assertThat(card).isNotNull();
        String pan = card.path("pan").asText();
        assertThat(pan).hasSize(16).startsWith("400000");
        return pan;
    }

    private static Map<String, Object> transactionRequest(String pan, String stan, Instant transmissionDateTime) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("mti", "0100");
        request.put("stan", stan);
        request.put("pan", pan);
        request.put("processingCode", "000000");
        request.put("amount", 1000);
        request.put("currencyCode", "643");
        request.put("transmissionDateTime", transmissionDateTime.toString());
        request.put("terminalId", "TERM0001");
        request.put("terminalType", "POS");
        request.put("merchantId", "MERCH0000000001");
        request.put("mcc", "5045");
        request.put("acquirerId", "ACQ001");
        request.put("issuerId", "ISS001");
        return request;
    }

    private static GenericContainer<?> service(String name) {
        Path jar = Path.of("..", name, "target", name + "-" + SERVICE_JAR_VERSION + ".jar");
        return new GenericContainer<>(JRE_IMAGE)
            .withCopyFileToContainer(MountableFile.forHostPath(jar), "/app.jar")
            .withCommand("java", "-jar", "/app.jar")
            .withNetwork(NETWORK)
            .withNetworkAliases(name)
            .withExposedPorts(8080)
            .withEnv("SERVER_PORT", "8080")
            .withEnv("POSTGRES_HOST", "postgres")
            .withEnv("POSTGRES_PORT", "5432")
            .withEnv("POSTGRES_USER", DB_USER)
            .withEnv("POSTGRES_PASSWORD", DB_PASSWORD)
            .withEnv("POSTGRES_DB", DB_NAME)
            .withEnv("SPRING_RABBITMQ_HOST", "rabbit")
            .withEnv("SPRING_RABBITMQ_PORT", "5672")
            .withEnv("SPRING_RABBITMQ_USERNAME", RABBIT_USER)
            .withEnv("SPRING_RABBITMQ_PASSWORD", RABBIT_PASSWORD)
            .waitingFor(Wait.forHttp("/health")
                .forStatusCode(200)
                .withStartupTimeout(Duration.ofMinutes(2)));
    }

    private static String url(GenericContainer<?> container) {
        return "http://" + container.getHost() + ":" + container.getMappedPort(8080);
    }

    private static int count(String sql, Object... parameters) {
        Integer value = db.queryForObject(sql, Integer.class, parameters);
        return value == null ? 0 : value;
    }

    private static BigDecimal decimal(String sql, Object... parameters) {
        BigDecimal value = db.queryForObject(sql, BigDecimal.class, parameters);
        return value == null ? BigDecimal.ZERO : value;
    }
}
