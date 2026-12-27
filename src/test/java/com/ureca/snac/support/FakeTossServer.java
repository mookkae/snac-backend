package com.ureca.snac.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 진짜 토스 테스트 환경에서 잰 답을 돌려주는 가짜 토스.
 * 주문번호 조회는 결제위젯 시크릿 키로 막혀 늘 404 NOT_FOUND_MERCHANT, paymentKey 조회는 결제 상태를 돌려줌.
 * 같은 멱등키면 첫 응답을 다시 주고, 응답 없이 끊긴 요청도 마찬가지.
 * 이미 취소된 결제를 새 키로 취소하면 400 ALREADY_CANCELED_PAYMENT, 승인 안 된 결제를 취소하면 403 NOT_CANCELABLE_PAYMENT.
 */
public class FakeTossServer {

    public enum Confirm {
        /**
         * 승인하고 200
         */
        APPROVE,
        /**
         * 승인했는데 응답은 500
         */
        APPROVE_BUT_FAIL,
        /**
         * 승인하지 않고 500
         */
        FAIL,
        /**
         * 이미 승인된 결제라 400 ALREADY_PROCESSED_PAYMENT
         */
        ALREADY_PROCESSED,
        /**
         * 카드 정보 오류로 400 INVALID_CARD_NUMBER
         */
        REJECT_CARD,
        /**
         * 카드사 오류로 400 CARD_PROCESSING_ERROR
         */
        CARD_PROCESSING_ERROR,
        /**
         * 은행 서비스 시간 밖이라 403 NOT_AVAILABLE_BANK
         */
        BANK_CLOSED,
        /**
         * 한도초과·잔액부족이라 403 REJECT_CARD_PAYMENT
         */
        CARD_DECLINED,
        /**
         * 첫 승인은 처리 중이라 409 IDEMPOTENT_REQUEST_PROCESSING(첫 응답으로 저장 안 함), 같은 키로 다시 오면 승인
         */
        PROCESSING_THEN_APPROVE,
        /**
         * 가맹점 등록 정보 오류라 400 NOT_REGISTERED_BUSINESS
         */
        MERCHANT_CONFIG
    }

    private static final String FAILED = "{\"code\":\"FAILED_INTERNAL_SYSTEM_PROCESSING\",\"message\":\"내부 시스템 처리 작업이 실패했습니다.\"}";
    private static final String PROCESSING = "{\"code\":\"IDEMPOTENT_REQUEST_PROCESSING\",\"message\":\"이전 멱등 요청이 처리중입니다.\"}";

    private final HttpServer server;
    private final Map<String, String> statusByOrder = new ConcurrentHashMap<>();
    private final Map<String, Confirm> confirmByOrder = new ConcurrentHashMap<>();
    private final Map<String, Integer> storedCode = new ConcurrentHashMap<>();
    private final Map<String, String> storedBody = new ConcurrentHashMap<>();
    private final AtomicInteger cancelCalls = new AtomicInteger();
    private final AtomicInteger executedCancels = new AtomicInteger();
    private final AtomicInteger requests = new AtomicInteger();
    private volatile int failFirstCancels = 0;
    private final Set<String> dropFirstResponse = ConcurrentHashMap.newKeySet();
    private final Set<String> processingAnswered = ConcurrentHashMap.newKeySet();
    private volatile String cancelRejectCode;
    private volatile Duration confirmHang = Duration.ZERO;
    private volatile boolean processingOnResend;

    public FakeTossServer() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool());
            server.createContext("/", this::handle);
            server.start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    public void reset() {
        statusByOrder.clear();
        confirmByOrder.clear();
        storedCode.clear();
        storedBody.clear();
        cancelCalls.set(0);
        executedCancels.set(0);
        requests.set(0);
        failFirstCancels = 0;
        dropFirstResponse.clear();
        processingAnswered.clear();
        cancelRejectCode = null;
        confirmHang = Duration.ZERO;
        processingOnResend = false;
    }

    /**
     * 모든 취소를 이 코드로 403 거절
     */
    public void rejectCancels(String code) {
        cancelRejectCode = code;
    }

    /**
     * 승인 응답을 이만큼 늦춤
     */
    public void hangConfirms(Duration hang) {
        confirmHang = hang;
    }

    /**
     * 첫 승인(confirm)이나 첫 취소(cancel)는 처리만 하고 응답 없이 연결을 끊음
     */
    public void dropFirstResponse(String kind) {
        dropFirstResponse.add(kind);
    }

    /**
     * 다시 온 같은 키 하나에는 첫 요청이 아직 처리 중이라 409, 그다음부터 첫 응답
     */
    public void answerProcessingOnResend() {
        processingOnResend = true;
    }

    /**
     * 결제창 인증까지 마친 결제(IN_PROGRESS)와 승인 요청에 줄 답
     */
    public void authenticated(String orderId, Confirm confirm) {
        statusByOrder.put(orderId, "IN_PROGRESS");
        confirmByOrder.put(orderId, confirm);
    }

    /**
     * 이미 승인된 결제(DONE)
     */
    public void approved(String orderId) {
        statusByOrder.put(orderId, "DONE");
    }

    public void failFirstCancels(int count) {
        failFirstCancels = count;
    }

    public String status(String orderId) {
        return statusByOrder.get(orderId);
    }

    public int executedCancels() {
        return executedCancels.get();
    }

    public int requests() {
        return requests.get();
    }

    public static String paymentKeyOf(String orderId) {
        return "pk_" + orderId;
    }

    private void handle(HttpExchange exchange) throws IOException {
        requests.incrementAndGet();
        String path = exchange.getRequestURI().getPath();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        // 장애 구간은 재생된 호출까지 센다
        int cancelCall = path.endsWith("/cancel") ? cancelCalls.incrementAndGet() : 0;
        int code;
        String response;
        if (key != null && storedCode.containsKey(key)) {
            if (processingOnResend) {
                processingOnResend = false;
                reply(exchange, 409, PROCESSING);
                return;
            }
            code = storedCode.get(key);
            response = storedBody.get(key);
        } else if (path.equals("/v1/payments/confirm")) {
            sleep(confirmHang);
            String orderId = body.replaceAll(".*\"orderId\"\\s*:\\s*\"([^\"]+)\".*", "$1");
            Confirm confirm = confirmByOrder.getOrDefault(orderId, Confirm.APPROVE);
            if (confirm == Confirm.ALREADY_PROCESSED) {
                statusByOrder.put(orderId, "DONE");
                code = 400;
                response = "{\"code\":\"ALREADY_PROCESSED_PAYMENT\",\"message\":\"이미 처리된 결제 입니다.\"}";
            } else if (confirm == Confirm.REJECT_CARD) {
                code = 400;
                response = "{\"code\":\"INVALID_CARD_NUMBER\",\"message\":\"카드번호를 다시 확인해주세요.\"}";
            } else if (confirm == Confirm.CARD_PROCESSING_ERROR) {
                code = 400;
                response = "{\"code\":\"CARD_PROCESSING_ERROR\",\"message\":\"카드사에서 오류가 발생했습니다.\"}";
            } else if (confirm == Confirm.BANK_CLOSED) {
                code = 403;
                response = "{\"code\":\"NOT_AVAILABLE_BANK\",\"message\":\"은행 서비스 시간이 아닙니다.\"}";
            } else if (confirm == Confirm.CARD_DECLINED) {
                code = 403;
                response = "{\"code\":\"REJECT_CARD_PAYMENT\",\"message\":\"한도초과 혹은 잔액부족으로 결제에 실패했습니다.\"}";
            } else if (confirm == Confirm.MERCHANT_CONFIG) {
                code = 400;
                response = "{\"code\":\"NOT_REGISTERED_BUSINESS\",\"message\":\"등록되지 않은 사업자 번호입니다.\"}";
            } else if (confirm == Confirm.PROCESSING_THEN_APPROVE && processingAnswered.add(orderId)) {
                reply(exchange, 409, PROCESSING);
                return;
            } else if (confirm == Confirm.FAIL) {
                code = 500;
                response = FAILED;
            } else {
                statusByOrder.put(orderId, "DONE");
                code = confirm == Confirm.APPROVE || confirm == Confirm.PROCESSING_THEN_APPROVE ? 200 : 500;
                response = code == 200 ? payment(orderId) : FAILED;
            }
            store(key, code, response);
        } else if (path.startsWith("/v1/payments/orders/")) {
            code = 404;
            response = "{\"code\":\"NOT_FOUND_MERCHANT\",\"message\":\"존재하지 않는 상점 정보 입니다.\"}";
        } else if (path.endsWith("/cancel")) {
            String orderId = path.replace("/v1/payments/pk_", "").replace("/cancel", "");
            String status = statusByOrder.get(orderId);
            if (cancelRejectCode != null) {
                code = 403;
                response = "{\"code\":\"" + cancelRejectCode + "\",\"message\":\"거절\"}";
            } else if ("CANCELED".equals(status)) {
                code = 400;
                response = "{\"code\":\"ALREADY_CANCELED_PAYMENT\",\"message\":\"이미 취소된 결제 입니다.\"}";
            } else if (!"DONE".equals(status)) {
                code = 403;
                response = "{\"code\":\"NOT_CANCELABLE_PAYMENT\",\"message\":\"취소 할 수 없는 결제 입니다.\"}";
            } else if (cancelCall <= failFirstCancels) {
                code = 500;
                response = FAILED;
            } else {
                statusByOrder.put(orderId, "CANCELED");
                executedCancels.incrementAndGet();
                code = 200;
                response = payment(orderId);
            }
            store(key, code, response);
        } else if (path.startsWith("/v1/payments/pk_")) {
            String orderId = path.substring("/v1/payments/pk_".length());
            if (statusByOrder.containsKey(orderId)) {
                code = 200;
                response = payment(orderId);
            } else {
                code = 404;
                response = "{\"code\":\"NOT_FOUND_PAYMENT\",\"message\":\"존재하지 않는 결제 정보 입니다.\"}";
            }
        } else {
            code = 404;
            response = "{\"code\":\"NOT_FOUND\",\"message\":\"없음\"}";
        }
        String kind = path.equals("/v1/payments/confirm") ? "confirm" : path.endsWith("/cancel") ? "cancel" : "";
        if (dropFirstResponse.remove(kind)) {
            exchange.close();
            return;
        }
        reply(exchange, code, response);
    }

    private static void reply(HttpExchange exchange, int code, String response) throws IOException {
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void store(String key, int code, String response) {
        if (key != null) {
            storedCode.put(key, code);
            storedBody.put(key, response);
        }
    }

    private String payment(String orderId) {
        String status = statusByOrder.get(orderId);
        String json = "{\"paymentKey\":\"" + paymentKeyOf(orderId) + "\",\"orderId\":\"" + orderId
                + "\",\"status\":\"" + status + "\",\"method\":\"카드\",\"totalAmount\":10000";
        if (!"IN_PROGRESS".equals(status) && !"EXPIRED".equals(status)) {
            json += ",\"approvedAt\":\"2026-12-06T10:00:00+09:00\"";
        }
        if ("CANCELED".equals(status)) {
            json += ",\"cancels\":[{\"cancelAmount\":10000,\"cancelReason\":\"취소\",\"canceledAt\":\"2026-12-06T10:01:00+09:00\"}]";
        }
        return json + "}";
    }
}
