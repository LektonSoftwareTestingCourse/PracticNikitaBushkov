package com.processing.api.support;

import io.restassured.builder.RequestSpecBuilder;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

import static io.restassured.RestAssured.given;

public final class Api {

    public static final String BIN = "400000";

    public static final RequestSpecification GATEWAY =
            jsonSpec(value("GATEWAY_URL", "http://localhost:8080"));
    public static final RequestSpecification CARD_MANAGEMENT =
            jsonSpec(value("CARD_MANAGEMENT_URL", "http://localhost:8081"));
    public static final RequestSpecification AUTHORIZATION =
            jsonSpec(value("AUTHORIZATION_URL", "http://localhost:8083"));
    public static final RequestSpecification LOGGER =
            jsonSpec(value("TRANSACTION_LOGGER_URL", "http://localhost:8088"));
    public static final RequestSpecification SWITCH =
            jsonSpec(value("SWITCH_URL", "http://localhost:8082"));
    public static final RequestSpecification MERCHANT =
            jsonSpec(value("MERCHANT_ACQUIRER_URL", "http://localhost:8084"));

    private static final AtomicLong SEQ = new AtomicLong(ThreadLocalRandom.current().nextInt(100_000, 900_000));

    private Api() {
    }

    public record Card(String id, String pan, String issuerId, String createdAt) {
    }

    public static Card createCard() {
        return createCard(BIN, 10_000_000, 100_000_000, 10_000_000);
    }

    public static Card createCard(long dailyLimit, long monthlyLimit, long balance) {
        return createCard(BIN, dailyLimit, monthlyLimit, balance);
    }

    public static Card createCard(String bin, long dailyLimit, long monthlyLimit, long balance) {
        Response response = given()
                .spec(GATEWAY)
                .body(cardBody(bin, dailyLimit, monthlyLimit, balance))
                .when()
                .post("/api/cards")
                .then()
                .statusCode(201)
                .extract()
                .response();
        return new Card(response.path("id"), response.path("pan"), response.path("issuerId"),
                response.path("createdAt"));
    }

    public static Map<String, Object> cardBody(String bin, long dailyLimit, long monthlyLimit, long balance) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("bin", bin);
        body.put("cardholderName", "API TEST CARD");
        body.put("currencyCode", "643");
        body.put("dailyLimit", dailyLimit);
        body.put("monthlyLimit", monthlyLimit);
        body.put("initialBalance", balance);
        return body;
    }

    public static void setStatus(String pan, String status) {
        given().spec(GATEWAY).body(Map.of("status", status))
                .when().patch("/api/cards/{pan}", pan)
                .then().statusCode(200);
    }

    public static String pan(String bin) {
        return bin + String.format("%010d", SEQ.getAndIncrement());
    }

    public static String stan() {
        return String.format("%06d", SEQ.getAndIncrement() % 1_000_000);
    }

    private static RequestSpecification jsonSpec(String baseUri) {
        return new RequestSpecBuilder()
                .setBaseUri(baseUri)
                .setContentType(ContentType.JSON)
                .setAccept(ContentType.JSON)
                .build();
    }

    private static String value(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }
}
