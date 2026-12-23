package com.processing.e2e.tests;

import io.restassured.http.ContentType;
import io.restassured.response.Response;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;

public class TrE2eTest {

    private static final String GATEWAY = "http://localhost:8080";
    private static final String NOTIFICATION = "http://localhost:8097";
    private static final String RABBIT = "http://localhost:15672";
    private static final String DB_URL = "jdbc:postgresql://localhost:5432/smp_db";
    private static final String COMPOSE_FILE = Path.of(System.getProperty("user.dir"),
            "..", "..", "docker-compose.yaml").toAbsolutePath().normalize().toString();
    private static final AtomicInteger SEQ =
            new AtomicInteger(ThreadLocalRandom.current().nextInt(100_000, 800_000));

    @BeforeClass
    public void waitForStack() {
        await().atMost(90, TimeUnit.SECONDS).pollInterval(2, TimeUnit.SECONDS)
                .until(() -> given().baseUri(GATEWAY).get("/health").statusCode() == 200);
    }

    @Test
    public void sc001_purchaseApproved() {
        String pan = createCard(100_000, 1_000_000, 10_000);
        String stan = nextStan();
        Response response = postTransaction(pan, stan, nextTerminalId(), 1_500);

        assertEquals(response.statusCode(), 200);
        assertEquals(response.path("status"), "APPROVED");
        assertEquals(response.path("responseCode"), "00");
        String rrn = response.path("rrn");
        String authCode = response.path("authCode");
        assertNotNull(rrn);
        assertNotNull(authCode);

        assertAmount(cardBalance(pan), 8_500);
        assertAmount(one("select available_balance from cards where pan=?", pan), 8_500);
        assertEquals(count("select count(*) from limit_usage where pan=?", pan), 1);
        assertAmount(one("select daily_amount from limit_usage where pan=?", pan), 1_500);
        assertAmount(one("select monthly_amount from limit_usage where pan=?", pan), 1_500);
        assertEquals(one("select status from reservations where pan=? and rrn=?", pan, rrn), "RESERVED");

        awaitLogged(pan, stan, "APPROVED", rrn, authCode, null, 1_500);
        awaitNotification("CardServiceReserveEvent", pan, rrn, 1_500, 1);
    }

    @Test
    public void sc002_decline51() {
        String pan = createCard(1_000_000, 10_000_000, 500);
        String stan = nextStan();
        Response response = postTransaction(pan, stan, nextTerminalId(), 1_000);

        assertEquals(response.statusCode(), 200);
        assertEquals(response.path("status"), "DECLINED");
        assertEquals(response.path("responseCode"), "51");
        assertEquals(response.path("declineReason"), "INSUFFICIENT_FUNDS");
        assertNull(response.path("rrn"));
        assertNull(response.path("authCode"));

        assertAmount(cardBalance(pan), 500);
        assertAmount(one("select available_balance from cards where pan=?", pan), 500);
        assertEquals(count("select count(*) from limit_usage where pan=?", pan), 0);
        assertEquals(count("select count(*) from reservations where pan=?", pan), 0);

        awaitLogged(pan, stan, "DECLINED", null, null, "INSUFFICIENT_FUNDS", 1_000);
        assertEquals(notificationCountByPan(pan), 0);
    }

    @Test
    public void sc003_decline61() {
        String pan = createCard(1_000, 10_000_000, 500_000);
        String stan = nextStan();
        Response response = postTransaction(pan, stan, nextTerminalId(), 5_000);

        assertEquals(response.statusCode(), 200);
        assertEquals(response.path("status"), "DECLINED");
        assertEquals(response.path("responseCode"), "61");
        assertEquals(response.path("declineReason"), "EXCEEDS_AMOUNT_LIMIT");
        assertNull(response.path("rrn"));
        assertNull(response.path("authCode"));

        assertAmount(cardBalance(pan), 500_000);
        assertAmount(one("select available_balance from cards where pan=?", pan), 500_000);
        assertEquals(count("select count(*) from limit_usage where pan=?", pan), 0);
        assertEquals(count("select count(*) from reservations where pan=?", pan), 0);

        awaitLogged(pan, stan, "DECLINED", null, null, "EXCEEDS_AMOUNT_LIMIT", 5_000);
        assertEquals(notificationCountByPan(pan), 0);
    }

    @Test
    public void sc004_rollback() {
        String pan = createCard(100_000, 1_000_000, 10_000);
        String stan = nextStan();
        Response purchase = postTransaction(pan, stan, nextTerminalId(), 1_500);
        assertEquals(purchase.statusCode(), 200);
        assertEquals(purchase.path("status"), "APPROVED");
        assertEquals(purchase.path("responseCode"), "00");
        String rrn = purchase.path("rrn");
        String authCode = purchase.path("authCode");
        assertNotNull(rrn);
        assertNotNull(authCode);
        assertAmount(cardBalance(pan), 8_500);
        assertEquals(one("select status from reservations where pan=? and rrn=?", pan, rrn), "RESERVED");

        Map<String, Object> body = Map.of("rrn", rrn, "pan", pan, "amount", 1_500);
        Response first = given().baseUri(GATEWAY).contentType(ContentType.JSON)
                .body(body).post("/api/cards/{pan}/rollback", pan);
        assertEquals(first.statusCode(), 200);
        assertAmount(first.path("availableBalance"), 10_000);

        Response second = given().baseUri(GATEWAY).contentType(ContentType.JSON)
                .body(body).post("/api/cards/{pan}/rollback", pan);
        assertEquals(second.statusCode(), 409, second.asString());
        assertEquals(second.path("error"), "RollbackAlreadySatisfiedException");
        assertEquals(second.path("serviceName"), "card-management");

        assertAmount(cardBalance(pan), 10_000);
        assertAmount(one("select available_balance from cards where pan=?", pan), 10_000);
        assertEquals(one("select status from reservations where pan=? and rrn=?", pan, rrn), "ROLLED_BACK");
        assertEquals(count("select count(*) from reservations where pan=?", pan), 1);
        assertEquals(count("select count(*) from reservation_rollbacks where pan=? and rrn=?", pan, rrn), 1);
        assertAmount(one("select sum(rollback_amount) from reservation_rollbacks where pan=? and rrn=?", pan, rrn), 1_500);

        awaitLogged(pan, stan, "APPROVED", rrn, authCode, null, 1_500);
        awaitNotification("CardServiceReserveEvent", pan, rrn, 1_500, 1);
        awaitNotification("CardServiceRollbackEvent", pan, rrn, 1_500, 1);
    }

    @Test
    public void sc005_publishFailure96() {
        String pan = createCard(100_000, 1_000_000, 10_000);
        String stan = nextStan();
        String terminalId = nextTerminalId();
        long amount = 1_500;

        try {
            runCompose("stop");
            await().atMost(30, TimeUnit.SECONDS).until(() -> !rabbitAvailable());

            Response response = postTransaction(pan, stan, terminalId, amount);
            assertEquals(response.statusCode(), 200);
            assertEquals(response.path("status"), "DECLINED");
            assertEquals(response.path("responseCode"), "96");
            assertEquals(response.path("declineReason"), "System error");
            assertNull(response.path("rrn"));
            assertNull(response.path("authCode"));

            assertAmount(cardBalance(pan), 10_000);
            assertAmount(one("select available_balance from cards where pan=?", pan), 10_000);
            String rrn = (String) one(
                    "select rrn from reservations where pan=? order by created_at desc limit 1", pan);
            assertNotNull(rrn);
            assertEquals(one("select status from reservations where pan=? and rrn=?", pan, rrn), "ROLLED_BACK");
            assertEquals(count("select count(*) from reservation_rollbacks where pan=? and rrn=?", pan, rrn), 1);
            assertAmount(one("select sum(rollback_amount) from reservation_rollbacks where pan=? and rrn=?", pan, rrn), amount);

            awaitNoLogged(pan);
            await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(2)).until(() ->
                    notificationCount("CardServiceReserveEvent", pan, rrn, amount) == 0
                            && notificationCount("CardServiceRollbackEvent", pan, rrn, amount) == 0);
        } finally {
            runCompose("start");
            await().atMost(120, TimeUnit.SECONDS).pollInterval(2, TimeUnit.SECONDS)
                    .until(() -> rabbitAvailable() && notificationHealthy());
        }
    }

    private String createCard(long dailyLimit, long monthlyLimit, long initialBalance) {
        long notificationsBefore = count(
                "select count(*) from card_notifications where event_type='CardServiceCreationEvent'");
        Response response = given().baseUri(GATEWAY).contentType(ContentType.JSON)
                .body(Map.of(
                        "bin", "400000",
                        "cardholderName", "TEST HOLDER",
                        "currencyCode", "643",
                        "dailyLimit", dailyLimit,
                        "monthlyLimit", monthlyLimit,
                        "initialBalance", initialBalance))
                .post("/api/cards");
        assertEquals(response.statusCode(), 201, response.asString());
        String pan = response.path("pan");
        await().atMost(15, TimeUnit.SECONDS).until(() -> count(
                "select count(*) from card_notifications where event_type='CardServiceCreationEvent'")
                > notificationsBefore);
        return pan;
    }

    private Response postTransaction(String pan, String stan, String terminalId, long amount) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mti", "0100");
        body.put("stan", stan);
        body.put("pan", pan);
        body.put("processingCode", "000000");
        body.put("amount", amount);
        body.put("currencyCode", "643");
        body.put("transmissionDateTime", Instant.now().truncatedTo(ChronoUnit.MILLIS).toString());
        body.put("terminalId", terminalId);
        body.put("terminalType", "POS");
        body.put("merchantId", String.format("MERCH%010d", SEQ.incrementAndGet()));
        body.put("mcc", "5411");
        body.put("acquirerId", "ACQ001");
        return given().baseUri(GATEWAY).contentType(ContentType.JSON).body(body).post("/api/transactions");
    }

    private static Object cardBalance(String pan) {
        return given().baseUri(GATEWAY).get("/api/cards/{pan}", pan).path("availableBalance");
    }

    private static void assertAmount(Object actual, long expected) {
        assertNotNull(actual);
        assertEquals(new BigDecimal(String.valueOf(actual)).compareTo(BigDecimal.valueOf(expected)), 0,
                "actual=" + actual + ", expected=" + expected);
    }

    private static void awaitLogged(String pan, String stan, String status, String rrn,
                                    String authCode, String declineReason, long amount) {
        await().atMost(15, TimeUnit.SECONDS).untilAsserted(() -> {
            Map<String, Object> tx = loggedTransaction(pan, stan);
            assertNotNull(tx, "Нет записи в логгере для stan=" + stan);
            assertEquals(tx.get("status"), status);
            assertEquals(tx.get("rrn"), rrn);
            assertEquals(tx.get("authCode"), authCode);
            assertEquals(tx.get("declineReason"), declineReason);
            assertAmount(tx.get("amount"), amount);
        });
    }

    private static Map<String, Object> loggedTransaction(String pan, String stan) {
        Response response = given().baseUri(GATEWAY)
                .queryParam("pan", pan).queryParam("limit", 50)
                .get("/api/transactions/search");
        assertEquals(response.statusCode(), 200);
        List<Map<String, Object>> transactions = response.jsonPath().getList("transactions");
        if (transactions == null) {
            return null;
        }
        return transactions.stream()
                .filter(tx -> stan.equals(tx.get("stan")))
                .findFirst()
                .orElse(null);
    }

    private static void awaitNoLogged(String pan) {
        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(3)).until(() -> {
            Response response = given().baseUri(GATEWAY).queryParam("pan", pan)
                    .get("/api/transactions/search");
            Number total = response.statusCode() == 200 ? response.path("total") : null;
            return total != null && total.longValue() == 0;
        });
    }

    private static void awaitNotification(String eventType, String pan, String rrn,
                                          long amount, long expected) {
        await().atMost(15, TimeUnit.SECONDS).untilAsserted(() ->
                assertEquals(notificationCount(eventType, pan, rrn, amount), expected));
    }

    private static long notificationCount(String eventType, String pan, String rrn, long amount) {
        return count("select count(*) from card_notifications where event_type=? "
                        + "and payload->>'pan'=? and payload->>'rrn'=? "
                        + "and (payload->>'amount')::numeric=?",
                eventType, pan, rrn, BigDecimal.valueOf(amount));
    }

    private static long notificationCountByPan(String pan) {
        return count("select count(*) from card_notifications where payload->>'pan'=? "
                + "and event_type in ('CardServiceReserveEvent','CardServiceRollbackEvent')", pan);
    }

    private static String nextStan() {
        return String.format("%06d", SEQ.incrementAndGet() % 1_000_000);
    }

    private static String nextTerminalId() {
        return String.format("TRM%05d", SEQ.incrementAndGet() % 100_000);
    }

    private static boolean rabbitAvailable() {
        try {
            return given().baseUri(RABBIT).auth().preemptive().basic("smp", "smp")
                    .get("/api/overview").statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean notificationHealthy() {
        try {
            return given().baseUri(NOTIFICATION).get("/actuator/health").statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private static void runCompose(String action) {
        try {
            Process process = new ProcessBuilder(
                    "docker", "compose", "-f", COMPOSE_FILE, action, "rabbitmq")
                    .inheritIO().start();
            assertEquals(process.waitFor(), 0, "docker compose " + action + " rabbitmq");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static Object one(String sql, Object... params) {
        try (Connection connection = DriverManager.getConnection(DB_URL, "smp_user", "smp_password");
             PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                statement.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getObject(1) : null;
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static long count(String sql, Object... params) {
        return ((Number) one(sql, params)).longValue();
    }
}
