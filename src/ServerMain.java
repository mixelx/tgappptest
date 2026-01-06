import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

/**
 * Минималистичный локальный сервер для Telegram Mini App:
 * - Раздаёт статику из ./web
 * - Предоставляет JSON API для баланса, игры и вывода (MVP: хранение в памяти)
 */
public class ServerMain {
    private static final SecureRandom RNG = new SecureRandom();

    // === Настройки (поменяйте под себя) ===
    private static final String APP_TITLE = "tgapp";
    private static final String RECEIVER_TON_ADDRESS = System.getenv().getOrDefault(
            "RECEIVER_TON_ADDRESS",
            "EQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAM9c" // placeholder
    );

    // === In-memory storage (MVP) ===
    private static final Map<String, UserState> USERS = new ConcurrentHashMap<>();

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        Path webRoot = Paths.get(System.getenv().getOrDefault("WEB_ROOT", "web")).toAbsolutePath().normalize();

        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
        server.createContext("/api/config", new ApiConfigHandler());
        server.createContext("/api/state", new ApiStateHandler());
        server.createContext("/api/topup/confirm", new ApiTopupConfirmHandler());
        server.createContext("/api/game/flip", new ApiFlipHandler());
        server.createContext("/api/withdraw", new ApiWithdrawHandler());
        // TON Connect manifest (лучше отдавать динамически, чтобы url/iconUrl совпадали с текущим доменом)
        server.createContext("/tonconnect-manifest.json", new TonConnectManifestHandler());
        server.createContext("/", new StaticHandler(webRoot));

        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();

        System.out.println("[" + APP_TITLE + "] Server started");
        System.out.println(" - URL: http://localhost:" + port + "/");
        System.out.println(" - WEB_ROOT: " + webRoot);
        System.out.println(" - RECEIVER_TON_ADDRESS: " + RECEIVER_TON_ADDRESS);
    }

    // =========================
    // API HANDLERS
    // =========================

    private static class ApiConfigHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendJson(ex, 405, "{\"error\":\"method_not_allowed\"}");
                return;
            }
            String body = "{"
                    + "\"receiverTonAddress\":" + jsonString(RECEIVER_TON_ADDRESS) + ","
                    + "\"serverTime\":" + jsonString(Instant.now().toString())
                    + "}";
            sendJson(ex, 200, body);
        }
    }

    private static class ApiStateHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendJson(ex, 405, "{\"error\":\"method_not_allowed\"}");
                return;
            }
            String userId = getUserId(ex).orElse("demo");
            UserState st = USERS.computeIfAbsent(userId, UserState::new);
            sendJson(ex, 200, st.toJson());
        }
    }

    /**
     * MVP подтверждения пополнения:
     * фронт после отправки транзакции вызывает этот эндпоинт, а сервер просто начисляет баланс.
     * В проде здесь нужно: проверка on-chain + защита от повтора + верификация initData.
     */
    private static class ApiTopupConfirmHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendJson(ex, 405, "{\"error\":\"method_not_allowed\"}");
                return;
            }
            String userId = getUserId(ex).orElse("demo");
            String body = readBody(ex);

            String asset = extractJsonString(body, "asset").orElse("TON");
            long amountNano = extractJsonLong(body, "amountNano").orElse(0L);
            String txRef = extractJsonString(body, "txRef").orElse("");

            if (amountNano <= 0) {
                sendJson(ex, 400, "{\"error\":\"invalid_amount\"}");
                return;
            }
            if (!("TON".equalsIgnoreCase(asset) || "USDT".equalsIgnoreCase(asset))) {
                sendJson(ex, 400, "{\"error\":\"invalid_asset\"}");
                return;
            }

            UserState st = USERS.computeIfAbsent(userId, UserState::new);
            if (st.hasSeenTx(txRef)) {
                sendJson(ex, 409, "{\"error\":\"duplicate_tx\"}");
                return;
            }
            st.markTxSeen(txRef);
            st.credit(asset, amountNano);

            sendJson(ex, 200, "{\"ok\":true,\"state\":" + st.toJson() + "}");
        }
    }

    private static class ApiFlipHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendJson(ex, 405, "{\"error\":\"method_not_allowed\"}");
                return;
            }
            String userId = getUserId(ex).orElse("demo");
            String body = readBody(ex);

            String asset = extractJsonString(body, "asset").orElse("TON");
            long betNano = extractJsonLong(body, "betNano").orElse(0L);
            String choice = extractJsonString(body, "choice").orElse("heads"); // heads|tails

            if (betNano <= 0) {
                sendJson(ex, 400, "{\"error\":\"invalid_bet\"}");
                return;
            }
            if (!("TON".equalsIgnoreCase(asset) || "USDT".equalsIgnoreCase(asset))) {
                sendJson(ex, 400, "{\"error\":\"invalid_asset\"}");
                return;
            }
            if (!("heads".equalsIgnoreCase(choice) || "tails".equalsIgnoreCase(choice))) {
                sendJson(ex, 400, "{\"error\":\"invalid_choice\"}");
                return;
            }

            UserState st = USERS.computeIfAbsent(userId, UserState::new);
            if (st.getBalance(asset) < betNano) {
                sendJson(ex, 409, "{\"error\":\"insufficient_funds\",\"state\":" + st.toJson() + "}");
                return;
            }

            boolean resultHeads = RNG.nextBoolean();
            boolean win = (resultHeads && "heads".equalsIgnoreCase(choice)) || (!resultHeads && "tails".equalsIgnoreCase(choice));

            st.debit(asset, betNano);
            long payout = win ? betNano * 2 : 0;
            if (payout > 0) st.credit(asset, payout);

            String resp = "{"
                    + "\"ok\":true,"
                    + "\"result\":" + jsonString(resultHeads ? "heads" : "tails") + ","
                    + "\"win\":" + (win ? "true" : "false") + ","
                    + "\"payoutNano\":" + payout + ","
                    + "\"state\":" + st.toJson()
                    + "}";
            sendJson(ex, 200, resp);
        }
    }

    private static class ApiWithdrawHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendJson(ex, 405, "{\"error\":\"method_not_allowed\"}");
                return;
            }
            String userId = getUserId(ex).orElse("demo");
            String body = readBody(ex);

            String asset = extractJsonString(body, "asset").orElse("TON");
            long amountNano = extractJsonLong(body, "amountNano").orElse(0L);
            String address = extractJsonString(body, "address").orElse("");

            if (amountNano <= 0) {
                sendJson(ex, 400, "{\"error\":\"invalid_amount\"}");
                return;
            }
            if (address == null || address.trim().isEmpty()) {
                sendJson(ex, 400, "{\"error\":\"invalid_address\"}");
                return;
            }
            if (!("TON".equalsIgnoreCase(asset) || "USDT".equalsIgnoreCase(asset))) {
                sendJson(ex, 400, "{\"error\":\"invalid_asset\"}");
                return;
            }

            UserState st = USERS.computeIfAbsent(userId, UserState::new);
            if (st.getBalance(asset) < amountNano) {
                sendJson(ex, 409, "{\"error\":\"insufficient_funds\",\"state\":" + st.toJson() + "}");
                return;
            }

            st.debit(asset, amountNano);
            String reqId = st.createWithdrawRequest(asset, amountNano, address);

            sendJson(ex, 200, "{\"ok\":true,\"requestId\":" + jsonString(reqId) + ",\"state\":" + st.toJson() + "}");
        }
    }

    // =========================
    // STATIC FILES
    // =========================

    private static class StaticHandler implements HttpHandler {
        private final Path webRoot;

        StaticHandler(Path webRoot) {
            this.webRoot = webRoot;
        }

        @Override
        public void handle(HttpExchange ex) throws IOException {
            if (!("GET".equalsIgnoreCase(ex.getRequestMethod()) || "HEAD".equalsIgnoreCase(ex.getRequestMethod()))) {
                sendText(ex, 405, "Method Not Allowed", "text/plain; charset=utf-8");
                return;
            }

            URI uri = ex.getRequestURI();
            String rawPath = Optional.ofNullable(uri.getPath()).orElse("/");
            String p = rawPath.equals("/") ? "/index.html" : rawPath;
            Path resolved = webRoot.resolve(p.substring(1)).normalize();
            if (!resolved.startsWith(webRoot)) {
                sendText(ex, 403, "Forbidden", "text/plain; charset=utf-8");
                return;
            }
            if (!Files.exists(resolved) || Files.isDirectory(resolved)) {
                sendText(ex, 404, "Not Found", "text/plain; charset=utf-8");
                return;
            }

            byte[] bytes = Files.readAllBytes(resolved);
            String ct = guessContentType(resolved.getFileName().toString());
            Headers h = ex.getResponseHeaders();
            h.set("Content-Type", ct);
            h.set("Cache-Control", "no-store");

            if ("HEAD".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(200, -1);
                ex.close();
                return;
            }

            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        }
    }

    private static class TonConnectManifestHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendJson(ex, 405, "{\"error\":\"method_not_allowed\"}");
                return;
            }
            String baseUrl = detectBaseUrl(ex);
            String body = "{"
                    + "\"url\":" + jsonString(baseUrl) + ","
                    + "\"name\":" + jsonString(APP_TITLE) + ","
                    + "\"iconUrl\":" + jsonString(baseUrl + "/icon.svg") + ","
                    + "\"termsOfUseUrl\":" + jsonString(baseUrl + "/") + ","
                    + "\"privacyPolicyUrl\":" + jsonString(baseUrl + "/")
                    + "}";
            sendJson(ex, 200, body);
        }
    }

    private static String guessContentType(String filename) {
        String f = filename.toLowerCase();
        if (f.endsWith(".html")) return "text/html; charset=utf-8";
        if (f.endsWith(".css")) return "text/css; charset=utf-8";
        if (f.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (f.endsWith(".json")) return "application/json; charset=utf-8";
        if (f.endsWith(".svg")) return "image/svg+xml";
        if (f.endsWith(".png")) return "image/png";
        return "application/octet-stream";
    }

    // =========================
    // HELPERS
    // =========================

    private static Optional<String> getUserId(HttpExchange ex) {
        // MVP: берём userId из query (?userId=...), иначе demo.
        // В проде: верифицировать Telegram initData и извлекать реальный user.id.
        return parseQuery(ex.getRequestURI().getRawQuery()).map(m -> m.get("userId")).filter(Objects::nonNull);
    }

    private static String detectBaseUrl(HttpExchange ex) {
        // Если сервер стоит за HTTPS-прокси (ngrok / cloudflare / nginx), обычно проставляются эти заголовки:
        // - X-Forwarded-Proto: https
        // - X-Forwarded-Host: your.domain
        Headers h = ex.getRequestHeaders();
        String proto = firstHeader(h, "X-Forwarded-Proto");
        String host = firstHeader(h, "X-Forwarded-Host");

        if (proto == null || proto.trim().isEmpty()) proto = "http";
        if (host == null || host.trim().isEmpty()) host = firstHeader(h, "Host");
        if (host == null || host.trim().isEmpty()) host = "localhost";

        return proto + "://" + host;
    }

    private static String firstHeader(Headers h, String name) {
        if (h == null) return null;
        java.util.List<String> vals = h.get(name);
        if (vals == null || vals.isEmpty()) return null;
        return vals.get(0);
    }

    private static Optional<Map<String, String>> parseQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.trim().isEmpty()) return Optional.empty();
        Map<String, String> out = new ConcurrentHashMap<>();
        String[] parts = rawQuery.split("&");
        for (String part : parts) {
            int idx = part.indexOf('=');
            if (idx < 0) continue;
            String k = urlDecode(part.substring(0, idx));
            String v = urlDecode(part.substring(idx + 1));
            out.put(k, v);
        }
        return Optional.of(out);
    }

    private static String urlDecode(String s) {
        try {
            return java.net.URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String readBody(HttpExchange ex) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) != -1) baos.write(buf, 0, r);
            return baos.toString("UTF-8");
        }
    }

    private static void sendJson(HttpExchange ex, int status, String body) throws IOException {
        sendText(ex, status, body, "application/json; charset=utf-8");
    }

    private static void sendText(HttpExchange ex, int status, String body, String contentType) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
        ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET,POST,OPTIONS");

        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(204, -1);
            ex.close();
            return;
        }

        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String jsonString(String s) {
        String esc = s == null ? "" : s
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
        return "\"" + esc + "\"";
    }

    // крайне простой JSON-парсер для MVP (ожидаем плоский объект)
    private static Optional<String> extractJsonString(String json, String key) {
        if (json == null) return Optional.empty();
        String needle = "\"" + key + "\"";
        int i = json.indexOf(needle);
        if (i < 0) return Optional.empty();
        int colon = json.indexOf(':', i + needle.length());
        if (colon < 0) return Optional.empty();
        int start = json.indexOf('"', colon + 1);
        if (start < 0) return Optional.empty();
        int end = json.indexOf('"', start + 1);
        if (end < 0) return Optional.empty();
        return Optional.of(json.substring(start + 1, end));
    }

    private static Optional<Long> extractJsonLong(String json, String key) {
        if (json == null) return Optional.empty();
        String needle = "\"" + key + "\"";
        int i = json.indexOf(needle);
        if (i < 0) return Optional.empty();
        int colon = json.indexOf(':', i + needle.length());
        if (colon < 0) return Optional.empty();
        int j = colon + 1;
        while (j < json.length() && Character.isWhitespace(json.charAt(j))) j++;
        int k = j;
        while (k < json.length() && (Character.isDigit(json.charAt(k)) || json.charAt(k) == '-')) k++;
        if (k == j) return Optional.empty();
        try {
            return Optional.of(Long.parseLong(json.substring(j, k)));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    // =========================
    // USER STATE
    // =========================

    private static class UserState {
        final String userId;
        long tonNano = 0;
        long usdtNano = 0; // MVP: "nano" как 1e-9 условной единицы; в проде для USDT нужно 1e6
        final Map<String, String> seenTx = new ConcurrentHashMap<>();
        final Map<String, WithdrawRequest> withdraws = new ConcurrentHashMap<>();

        UserState(String userId) {
            this.userId = userId;
        }

        long getBalance(String asset) {
            if ("USDT".equalsIgnoreCase(asset)) return usdtNano;
            return tonNano;
        }

        void credit(String asset, long amountNano) {
            if ("USDT".equalsIgnoreCase(asset)) usdtNano += amountNano;
            else tonNano += amountNano;
        }

        void debit(String asset, long amountNano) {
            if ("USDT".equalsIgnoreCase(asset)) usdtNano -= amountNano;
            else tonNano -= amountNano;
        }

        boolean hasSeenTx(String txRef) {
            if (txRef == null || txRef.trim().isEmpty()) return false;
            return seenTx.containsKey(txRef);
        }

        void markTxSeen(String txRef) {
            if (txRef == null || txRef.trim().isEmpty()) return;
            seenTx.put(txRef, Instant.now().toString());
        }

        String createWithdrawRequest(String asset, long amountNano, String address) {
            String id = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(9));
            WithdrawRequest wr = new WithdrawRequest(id, asset.toUpperCase(), amountNano, address, Instant.now().toString());
            withdraws.put(id, wr);
            return id;
        }

        String toJson() {
            return "{"
                    + "\"userId\":" + jsonString(userId) + ","
                    + "\"balances\":{"
                    + "\"TON\":{\"nano\":" + tonNano + "},"
                    + "\"USDT\":{\"nano\":" + usdtNano + "}"
                    + "},"
                    + "\"withdrawCount\":" + withdraws.size()
                    + "}";
        }

        private static byte[] randomBytes(int n) {
            byte[] b = new byte[n];
            RNG.nextBytes(b);
            return b;
        }
    }

    @SuppressWarnings("unused")
    private static class WithdrawRequest {
        final String id;
        final String asset;
        final long amountNano;
        final String address;
        final String createdAtIso;

        WithdrawRequest(String id, String asset, long amountNano, String address, String createdAtIso) {
            this.id = id;
            this.asset = asset;
            this.amountNano = amountNano;
            this.address = address;
            this.createdAtIso = createdAtIso;
        }
    }
}


