import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 부하 테스트용 토스 흉내 서버. 진짜 토스 테스트 API에서 잰 답과 응답 시간을 그대로 낸다.
 * 같은 멱등키면 첫 응답(오류 포함)을 다시 주고, 같은 키가 처리 중이면 409, 같은 결제에 다른 키 취소가 처리 중이면 403.
 * 이미 취소된 결제를 새 키로 취소하면 400, 없는 결제 조회는 404, 주문번호 조회는 결제위젯 키라 늘 404.
 * 취소 장애는 멱등키마다 한 번 정해 500을 준다(테스트 헤더로 일으킨 장애와 같음).
 * 실행: java TossEmulator.java (환경 변수 PORT, CANCEL_FAILURE_RATE, CONFIRM_DELAY_MS, CANCEL_DELAY_MS, INQUIRY_DELAY_MS)
 * GET /__stats 는 승인·취소·장애 수, GET /__done 은 승인된 채 취소되지 않은 paymentKey 목록.
 */
public class TossEmulator {

    static final int PORT = Integer.parseInt(env("PORT", "18800"));
    static final double CANCEL_FAILURE_RATE = Double.parseDouble(env("CANCEL_FAILURE_RATE", "0.0"));
    static final long CONFIRM_DELAY_MS = Long.parseLong(env("CONFIRM_DELAY_MS", "500"));
    static final long CANCEL_DELAY_MS = Long.parseLong(env("CANCEL_DELAY_MS", "400"));
    static final long INQUIRY_DELAY_MS = Long.parseLong(env("INQUIRY_DELAY_MS", "200"));
    static final ZoneOffset KST = ZoneOffset.ofHours(9);

    record Response(int code, String body) {
        static Response error(int code, String name, String message) {
            return new Response(code, "{\"code\":" + q(name) + ",\"message\":" + q(message) + "}");
        }
    }

    enum Status { DONE, CANCELED }

    static final class Payment {
        final String paymentKey;
        final String orderId;
        final long amount;
        final String approvedAt = now();
        Status status = Status.DONE;
        final List<String> cancels = new ArrayList<>();

        Payment(String paymentKey, String orderId, long amount) {
            this.paymentKey = paymentKey;
            this.orderId = orderId;
            this.amount = amount;
        }

        boolean isCanceled() {
            return status == Status.CANCELED;
        }

        void cancel(String reason) {
            status = Status.CANCELED;
            cancels.add("{\"cancelAmount\":" + amount + ",\"cancelReason\":" + q(reason) + ",\"canceledAt\":" + q(now()) + "}");
        }

        String toJson() {
            return "{\"paymentKey\":" + q(paymentKey) + ",\"orderId\":" + q(orderId) + ",\"status\":" + q(status.name())
                    + ",\"method\":\"카드\",\"totalAmount\":" + amount + ",\"approvedAt\":" + q(approvedAt)
                    + ",\"cancels\":[" + String.join(",", cancels) + "]}";
        }
    }

    static final Object LOCK = new Object();
    static final Map<String, Payment> PAYMENTS = new HashMap<>();
    static final Map<String, Response> REPLAYS = new HashMap<>();
    static final Set<String> IN_PROGRESS = new HashSet<>();
    static final Set<String> CANCELLING = new HashSet<>();
    static final Map<String, Long> STATS = new HashMap<>(Map.of(
            "confirm", 0L, "cancel_ok", 0L, "cancel_fault", 0L, "replay", 0L, "conflict", 0L));

    public static void main(String[] args) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", PORT), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", TossEmulator::handle);
        server.start();
        System.out.println("toss emulator :" + PORT + " cancel_failure_rate=" + CANCEL_FAILURE_RATE);
    }

    static void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        Response response = "GET".equals(exchange.getRequestMethod()) ? get(path) : post(path, body, key);
        byte[] bytes = response.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(response.code(), bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    static Response get(String path) {
        if (path.equals("/__stats")) {
            return stats();
        }
        if (path.equals("/__done")) {
            return done();
        }
        sleep(INQUIRY_DELAY_MS);
        if (path.startsWith("/v1/payments/orders/")) {
            return Response.error(404, "NOT_FOUND_MERCHANT", "존재하지 않는 상점 정보 입니다.");
        }
        return inquire(path.substring("/v1/payments/".length()));
    }

    static Response post(String path, String body, String key) {
        if (path.equals("/v1/payments/confirm")) {
            return idempotent(path, key, null, CONFIRM_DELAY_MS,
                    () -> confirm(field(body, "paymentKey"), field(body, "orderId"), field(body, "amount")));
        }
        if (path.endsWith("/cancel")) {
            String paymentKey = path.substring("/v1/payments/".length(), path.length() - "/cancel".length());
            return idempotent(path, key, paymentKey, CANCEL_DELAY_MS,
                    () -> cancel(paymentKey, field(body, "cancelReason")));
        }
        return Response.error(404, "NOT_FOUND", "없음");
    }

    // 멱등키 층: 결제 동작 바깥에서 재생·처리 중·동시 취소를 가름
    static Response idempotent(String path, String key, String cancelTarget, long delayMs, Supplier<Response> action) {
        String replayKey = path + "|" + key;
        synchronized (LOCK) {
            if (key != null && REPLAYS.containsKey(replayKey)) {
                count("replay");
                return REPLAYS.get(replayKey);
            }
            if (key != null && IN_PROGRESS.contains(replayKey)) {
                count("conflict");
                return Response.error(409, "IDEMPOTENT_REQUEST_PROCESSING", "이전 멱등 요청이 처리중입니다.");
            }
            if (cancelTarget != null && CANCELLING.contains(cancelTarget)) {
                count("conflict");
                return Response.error(403, "FORBIDDEN_CONSECUTIVE_REQUEST", "반복적인 요청은 허용되지 않습니다. 잠시 후 다시 시도해주세요.");
            }
            if (key != null) {
                IN_PROGRESS.add(replayKey);
            }
            if (cancelTarget != null) {
                CANCELLING.add(cancelTarget);
            }
        }
        try {
            sleep(delayMs);
            Response response = action.get();
            synchronized (LOCK) {
                if (key != null) {
                    REPLAYS.put(replayKey, response);
                }
            }
            return response;
        } finally {
            synchronized (LOCK) {
                IN_PROGRESS.remove(replayKey);
                if (cancelTarget != null) {
                    CANCELLING.remove(cancelTarget);
                }
            }
        }
    }

    static Response confirm(String paymentKey, String orderId, String amount) {
        synchronized (LOCK) {
            Payment existing = PAYMENTS.get(paymentKey);
            if (existing != null && !existing.orderId.equals(orderId)) {
                return Response.error(403, "FORBIDDEN_REQUEST", "허용되지 않은 요청입니다.");
            }
            if (existing != null) {
                return Response.error(400, "ALREADY_PROCESSED_PAYMENT", "이미 처리된 결제 입니다.");
            }
            Payment payment = new Payment(paymentKey, orderId, Long.parseLong(amount));
            PAYMENTS.put(paymentKey, payment);
            count("confirm");
            return new Response(200, payment.toJson());
        }
    }

    static Response cancel(String paymentKey, String reason) {
        synchronized (LOCK) {
            Payment payment = PAYMENTS.get(paymentKey);
            if (payment == null) {
                return Response.error(404, "NOT_FOUND_PAYMENT", "존재하지 않는 결제 정보 입니다.");
            }
            if (payment.isCanceled()) {
                return Response.error(400, "ALREADY_CANCELED_PAYMENT", "이미 취소된 결제 입니다.");
            }
            if (ThreadLocalRandom.current().nextDouble() < CANCEL_FAILURE_RATE) {
                count("cancel_fault");
                return Response.error(500, "FAILED_INTERNAL_SYSTEM_PROCESSING", "내부 시스템 처리 작업이 실패했습니다. 잠시 후 다시 시도해주세요.");
            }
            payment.cancel(reason);
            count("cancel_ok");
            return new Response(200, payment.toJson());
        }
    }

    static Response inquire(String paymentKey) {
        synchronized (LOCK) {
            Payment payment = PAYMENTS.get(paymentKey);
            return payment == null ? Response.error(404, "NOT_FOUND_PAYMENT", "존재하지 않는 결제 정보 입니다.")
                    : new Response(200, payment.toJson());
        }
    }

    static Response stats() {
        synchronized (LOCK) {
            long done = PAYMENTS.values().stream().filter(p -> !p.isCanceled()).count();
            StringBuilder sb = new StringBuilder("{");
            STATS.forEach((k, v) -> sb.append(q(k)).append(':').append(v).append(','));
            return new Response(200, sb.append("\"payments\":").append(PAYMENTS.size())
                    .append(",\"done_not_canceled\":").append(done).append('}').toString());
        }
    }

    static Response done() {
        synchronized (LOCK) {
            List<String> keys = PAYMENTS.values().stream().filter(p -> !p.isCanceled()).map(p -> q(p.paymentKey)).toList();
            return new Response(200, "[" + String.join(",", keys) + "]");
        }
    }

    // 요청 본문은 앱이 보내는 평평한 JSON이라 필드 하나씩 꺼냄
    static String field(String json, String name) {
        Matcher m = Pattern.compile("\"" + name + "\"\\s*:\\s*(\"((?:[^\"\\\\]|\\\\.)*)\"|[-0-9.]+)").matcher(json);
        if (!m.find()) {
            return null;
        }
        return m.group(2) != null ? m.group(2) : m.group(1);
    }

    static String q(String s) {
        return s == null ? "null" : "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    static String now() {
        return OffsetDateTime.now(KST).truncatedTo(ChronoUnit.SECONDS).toString();
    }

    static void count(String name) {
        STATS.merge(name, 1L, Long::sum);
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
