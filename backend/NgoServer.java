package backend;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ConcurrentHashMap;
import java.security.SecureRandom;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.util.Base64;
import java.util.Map;
import java.util.List;
import java.util.HexFormat;
import java.util.Locale;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.math.BigDecimal;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * =========================================================================
 * Ayush NGO - Advanced Java REST Server with File Persistence
 * =========================================================================
 * - Standards: Java SE 17 / 21 / 27
 * - Features:
 *   1. Full CORS Support for frontend & cross-port access
 *   2. Endpoints:
 *      - GET  /api/health
 *      - GET  /api/stats
 *      - GET  /api/projects
 *      - GET  /api/news
 *      - GET  /api/donations/recent
 *      - POST /api/contact      (Saves to data/contacts.json)
 *      - POST /api/donate       (Saves to data/donations.json)
 *      - POST /api/volunteer    (Saves to data/volunteers.json)
 *   3. Embedded Static File Server (Direct hosting at http://localhost:PORT)
 * =========================================================================
 */
public class NgoServer {

    private static final Path WEB_ROOT = Paths.get(".").toAbsolutePath().normalize();
    private static final Path DATA_DIR = Paths.get(System.getenv().getOrDefault(
            "DATA_DIR", Paths.get(System.getProperty("user.home"), ".ayush-ngo-data").toString())).toAbsolutePath().normalize();
    private static final Path DATABASE_FILE = DATA_DIR.resolve("ayushngo.sqlite");
    private static final String DATABASE_URL = "jdbc:sqlite:" + DATABASE_FILE.toString().replace('\\', '/');
    private static final Object DATABASE_LOCK = new Object();
    private static final String FRONTEND_ORIGIN = System.getenv().getOrDefault("FRONTEND_ORIGIN", "http://localhost:8080");
    private static final int MAX_REQUEST_BYTES = 16_384;
    private static final Map<String, AuthSession> AUTH_SESSIONS = new ConcurrentHashMap<>();
    private static final SecureRandom AUTH_RANDOM = new SecureRandom();

    public static void main(String[] args) throws IOException {
        // Ensure data directory exists
        if (!Files.exists(DATA_DIR)) {
            Files.createDirectories(DATA_DIR);
        }
        initializeDatabase();
        migrateLegacyFiles();

        int selectedPort = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", selectedPort), 0);

        server.setExecutor(Executors.newFixedThreadPool(16));

        // Register REST API Endpoints
        server.createContext("/api/health", new HealthHandler());
        server.createContext("/api/stats", new StatsHandler());
        server.createContext("/api/projects", new ProjectsHandler());
        server.createContext("/api/news", new NewsHandler());
        server.createContext("/api/donations/recent", new RecentDonationsHandler());
        server.createContext("/api/contact", new ContactHandler());
        server.createContext("/api/donate", new DonateHandler());
        server.createContext("/api/payment/config", new PaymentConfigHandler());
        server.createContext("/api/payment/order", new PaymentOrderHandler());
        server.createContext("/api/payment/return", new PaymentReturnHandler());
        server.createContext("/api/volunteer", new VolunteerHandler());
        server.createContext("/api/newsletter", new NewsletterHandler());
        server.createContext("/api/auth", new AuthHandler());
        server.createContext("/api/profile", new AuthHandler());
        server.createContext("/api/donations", new AuthHandler());

        // Static Web Files Handler
        server.createContext("/", new StaticFileHandler());

        server.start();

        System.out.println("===============================================================");
        System.out.println(">>> Ayush NGO Advanced NGO Backend is ONLINE!");
        System.out.println(">>> Local Web URL : http://localhost:" + selectedPort + "/index.html");
        System.out.println(">>> All Pages     : http://localhost:" + selectedPort + "/showcase.html");
        System.out.println(">>> Health Check  : http://localhost:" + selectedPort + "/api/health");
        System.out.println(">>> Active Port   : " + selectedPort);
        System.out.println(">>> Database      : " + DATABASE_FILE);
        System.out.println(">>> Press Ctrl + C to stop the server");
        System.out.println("===============================================================");
    }

    private static void setCorsHeaders(HttpExchange exchange) {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin != null && (origin.equals(FRONTEND_ORIGIN) || origin.equals("http://localhost:8085") || isLocalDevelopmentOrigin(origin))) {
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", origin);
            exchange.getResponseHeaders().set("Vary", "Origin");
            exchange.getResponseHeaders().set("Access-Control-Allow-Credentials", "true");
        }
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, PUT, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, Authorization, X-XSRF-TOKEN");
    }

    private static boolean isLocalDevelopmentOrigin(String origin) {
        try {
            URI uri = URI.create(origin);
            String host = uri.getHost();
            return "http".equalsIgnoreCase(uri.getScheme()) && uri.getPort() > 0 && host != null
                    && (host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1") || host.equals("::1"));
        } catch (IllegalArgumentException ignored) { return false; }
    }

    private static void sendJsonResponse(HttpExchange exchange, int statusCode, String jsonResponse) throws IOException {
        setCorsHeaders(exchange);
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("Referrer-Policy", "strict-origin-when-cross-origin");
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        byte[] bytes = jsonResponse.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String readRequestBody(HttpExchange exchange) throws IOException {
        try (InputStream body = exchange.getRequestBody()) {
            byte[] bytes = body.readNBytes(MAX_REQUEST_BYTES + 1);
            if (bytes.length > MAX_REQUEST_BYTES) throw new IOException("Request body too large");
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static boolean isJsonRequest(HttpExchange exchange) {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        return contentType != null && contentType.toLowerCase().startsWith("application/json");
    }

    private static void initializeDatabase() throws IOException {
        try {
            Class.forName("org.sqlite.JDBC");
            try (Connection connection = databaseConnection(); java.sql.Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA journal_mode=WAL");
                statement.execute("CREATE TABLE IF NOT EXISTS app_records (id INTEGER PRIMARY KEY AUTOINCREMENT, category TEXT NOT NULL, payload TEXT NOT NULL, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
                statement.execute("CREATE INDEX IF NOT EXISTS ix_app_records_category_id ON app_records(category, id)");
                statement.execute("CREATE TABLE IF NOT EXISTS user_accounts (email TEXT PRIMARY KEY COLLATE NOCASE, encoded TEXT NOT NULL, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
                statement.execute("CREATE TABLE IF NOT EXISTS app_settings (setting TEXT PRIMARY KEY, value TEXT NOT NULL)");
            }
        } catch (Exception e) {
            throw new IOException("Could not initialize the Ayush NGO database. Check SQLite driver and DATA_DIR permissions.", e);
        }
    }

    private static Connection databaseConnection() throws SQLException {
        Connection connection = DriverManager.getConnection(DATABASE_URL);
        try (java.sql.Statement statement = connection.createStatement()) { statement.execute("PRAGMA busy_timeout=5000"); }
        return connection;
    }

    private static void migrateLegacyFiles() throws IOException {
        String[] legacyFiles = {"contacts.jsonl", "donations.jsonl", "volunteers.jsonl", "newsletter.jsonl"};
        synchronized (DATABASE_LOCK) {
            try (Connection connection = databaseConnection()) {
                try (PreparedStatement check = connection.prepareStatement("SELECT 1 FROM app_settings WHERE setting=?")) {
                    check.setString(1, "legacy_file_import_v1");
                    try (ResultSet result = check.executeQuery()) { if (result.next()) return; }
                }
                connection.setAutoCommit(false);
                try {
                    try (PreparedStatement insertRecord = connection.prepareStatement("INSERT INTO app_records(category,payload) VALUES(?,?)")) {
                        for (String fileName : legacyFiles) {
                            Path legacy = DATA_DIR.resolve(fileName);
                            if (!Files.exists(legacy)) legacy = WEB_ROOT.resolve("data").resolve(fileName);
                            if (!Files.exists(legacy)) continue;
                            String category = fileName.substring(0, fileName.length() - ".jsonl".length());
                            for (String row : Files.readAllLines(legacy, StandardCharsets.UTF_8)) {
                                if (row.isBlank()) continue;
                                insertRecord.setString(1, category);
                                insertRecord.setString(2, row);
                                insertRecord.addBatch();
                            }
                        }
                        insertRecord.executeBatch();
                    }
                    Path accountFile = DATA_DIR.resolve("accounts.tsv");
                    if (Files.exists(accountFile)) {
                        try (PreparedStatement insertAccount = connection.prepareStatement("INSERT OR IGNORE INTO user_accounts(email,encoded) VALUES(?,?)")) {
                            for (String row : Files.readAllLines(accountFile, StandardCharsets.UTF_8)) {
                                try {
                                    Account account = AuthHandler.decode(row);
                                    insertAccount.setString(1, account.email());
                                    insertAccount.setString(2, row);
                                    insertAccount.addBatch();
                                } catch (RuntimeException ignored) { /* Skip malformed legacy account rows. */ }
                            }
                            insertAccount.executeBatch();
                        }
                    }
                    try (PreparedStatement mark = connection.prepareStatement("INSERT INTO app_settings(setting,value) VALUES(?,?)")) {
                        mark.setString(1, "legacy_file_import_v1");
                        mark.setString(2, Instant.now().toString());
                        mark.executeUpdate();
                    }
                    connection.commit();
                } catch (Exception e) {
                    connection.rollback();
                    throw new IOException("Could not import existing NGO data into SQLite.", e);
                }
            } catch (SQLException e) { throw new IOException("Could not connect to the Ayush NGO database.", e); }
        }
    }

    private static synchronized boolean appendToFile(String filename, String data) {
        String category = switch (filename) {
            case "contacts.jsonl" -> "contacts";
            case "donations.jsonl" -> "donations";
            case "volunteers.jsonl" -> "volunteers";
            case "newsletter.jsonl" -> "newsletter";
            default -> null;
        };
        if (category == null) return false;
        try (Connection connection = databaseConnection(); PreparedStatement insert = connection.prepareStatement("INSERT INTO app_records(category,payload) VALUES(?,?)")) {
            insert.setString(1, category);
            insert.setString(2, data);
            return insert.executeUpdate() == 1;
        } catch (SQLException e) {
            System.err.println("Could not save a record in the database.");
            return false;
        }
    }

    private static List<String> databaseRecords(String category) {
        List<String> records = new java.util.ArrayList<>();
        try (Connection connection = databaseConnection(); PreparedStatement query = connection.prepareStatement("SELECT payload FROM app_records WHERE category=? ORDER BY id")) {
            query.setString(1, category);
            try (ResultSet rows = query.executeQuery()) { while (rows.next()) records.add(rows.getString(1)); }
        } catch (SQLException e) { System.err.println("Could not read records from the database."); }
        return records;
    }

    private static String jsonString(String body, String field) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(
                "\\\"" + java.util.regex.Pattern.quote(field) + "\\\"\\s*:\\s*\\\"((?:\\\\.|[^\\\"\\\\])*)\\\"").matcher(body);
        return matcher.find() ? unescapeJson(matcher.group(1)).trim() : null;
    }

    private static String unescapeJson(String value) {
        StringBuilder result = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\\' || i + 1 >= value.length()) { result.append(c); continue; }
            char escaped = value.charAt(++i);
            switch (escaped) {
                case '"' -> result.append('"'); case '\\' -> result.append('\\'); case '/' -> result.append('/');
                case 'b' -> result.append('\b'); case 'f' -> result.append('\f'); case 'n' -> result.append('\n');
                case 'r' -> result.append('\r'); case 't' -> result.append('\t');
                case 'u' -> { if (i + 4 >= value.length()) throw new IllegalArgumentException("Invalid JSON escape"); result.append((char) Integer.parseInt(value.substring(i + 1, i + 5), 16)); i += 4; }
                default -> throw new IllegalArgumentException("Invalid JSON escape");
            }
        }
        return result.toString();
    }

    private static boolean validEmail(String email) {
        return email != null && email.length() <= 254 && email.matches("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    }

    private static boolean validField(String body, String field, int min, int max) {
        String value = jsonString(body, field);
        return value != null && value.length() >= min && value.length() <= max;
    }

    private static String jsonNumber(String body, String field) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(
                "\\\"" + java.util.regex.Pattern.quote(field) + "\\\"\\s*:\\s*(-?[0-9]+(?:\\.[0-9]+)?)").matcher(body);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static boolean validJsonObject(String body) {
        return body != null && body.trim().startsWith("{") && body.trim().endsWith("}");
    }

    // 1. Health Handler
    static class HealthHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                setCorsHeaders(exchange);
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            String json = """
                {
                  "status": "UP",
                  "service": "Ayush NGO Advanced Java Backend",
                  "version": "2.0.0",
                  "timestamp": "%s"
                }
                """.formatted(Instant.now());
            sendJsonResponse(exchange, 200, json);
        }
    }

    // 2. Stats Handler
    static class StatsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                setCorsHeaders(exchange);
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            sendJsonResponse(exchange, 200, "{\"available\":false,\"message\":\"Verified impact data has not been configured.\"}");
        }
    }

    // 3. Projects Handler
    static class ProjectsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                setCorsHeaders(exchange);
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            String json = """
                [
                  {
                    "id": "shiksha-2026",
                    "title": "Shiksha Mission 2026",
                    "category": "Education",
                    "description": "Providing digital classrooms, free uniforms, and nutritious midday meals to remote rural schools.",
                    "sampleData": true,
                    "image": "https://images.unsplash.com/photo-1509062522246-3755977927d7?auto=format&fit=crop&w=800&q=80"
                  },
                  {
                    "id": "mobile-health-vans",
                    "title": "Mobile Health Vans",
                    "category": "Healthcare",
                    "description": "Equipped medical vans bringing free doctor consultations and medicines to remote villages.",
                    "sampleData": true,
                    "image": "https://images.unsplash.com/photo-1584515979956-d9f6e5d09982?auto=format&fit=crop&w=800&q=80"
                  },
                  {
                    "id": "clean-earth-drive",
                    "title": "Clean Earth Drive",
                    "category": "Environment",
                    "description": "Planting native trees, restoring polluted water bodies, and advocating plastic-free urban areas.",
                    "sampleData": true,
                    "image": "https://images.unsplash.com/photo-1542601906990-b4d3fb778b09?auto=format&fit=crop&w=800&q=80"
                  }
                ]
                """;
            sendJsonResponse(exchange, 200, json);
        }
    }

    // 4. News Handler
    static class NewsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                setCorsHeaders(exchange);
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            String json = """
                [
                  {
                    "id": 1,
                    "badge": "News 1",
                    "meta": "PRESS RELEASE • OCT 2026",
                    "title": "Winter Relief Program Update",
                                        "excerpt": "An illustrative update about community support during winter.",
                                        "details": "This sample article is placeholder content and should be replaced with a verified update before publication.",
                                        "sampleData": true
                  },
                  {
                    "id": 2,
                    "image": "https://images.unsplash.com/photo-1516321318423-f06f85e504b3?auto=format&fit=crop&w=800&q=80",
                    "meta": "EDUCATION • SEP 2026",
                    "title": "New Computer Lab Opened in Rural High School",
                                        "excerpt": "An illustrative update about expanding access to digital learning.",
                                        "details": "This sample article is placeholder content and should be replaced with a verified update before publication.",
                                        "sampleData": true
                                    },
                                    {
                                        "id": 3,
                                        "image": "https://images.unsplash.com/photo-1584515979956-d9f6e5d09982?auto=format&fit=crop&w=800&q=80",
                                        "meta": "HEALTHCARE • AUG 2026",
                                        "title": "Community Vision Care Program",
                                        "excerpt": "An illustrative update about community health services.",
                                        "details": "This sample article is placeholder content and should be replaced with a verified update before publication.",
                                        "sampleData": true
                                    },
                                    {
                                        "id": 4,
                                        "image": "https://images.unsplash.com/photo-1542601906990-b4d3fb778b09?auto=format&fit=crop&w=800&q=80",
                                        "meta": "ENVIRONMENT • JUL 2026",
                                        "title": "Community Rainwater Harvesting Unit Installed",
                                        "excerpt": "An illustrative update about community-led water conservation.",
                                        "details": "This sample article is placeholder content and should be replaced with a verified update before publication.",
                                        "sampleData": true
                  }
                ]
                """;
            sendJsonResponse(exchange, 200, json);
        }
    }

    // 5. Recent Donations Handler
    static class RecentDonationsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                setCorsHeaders(exchange);
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            sendJsonResponse(exchange, 200, "[]");
        }
    }

    // 6. Contact Form Handler (POST /api/contact)
    static class ContactHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                setCorsHeaders(exchange);
                exchange.sendResponseHeaders(204, -1);
                return;
            }

            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
                return;
            }

            String body;
            try { body = readRequestBody(exchange); }
            catch (IOException e) { sendJsonResponse(exchange, 413, "{\"success\":false,\"message\":\"Submission is too large.\"}"); return; }
            if (!isJsonRequest(exchange) || !validJsonObject(body) || !validEmail(jsonString(body, "email"))
                    || !validField(body, "name", 1, 120) || !validField(body, "subject", 1, 200)
                    || !validField(body, "message", 1, 4000)) {
                sendJsonResponse(exchange, 400, "{\"success\":false,\"message\":\"Enter a valid name, email, and message.\"}"); return;
            }
            if (!appendToFile("contacts.jsonl", body)) { sendJsonResponse(exchange, 500, "{\"success\":false,\"message\":\"Message storage is unavailable. Please try again later.\"}"); return; }

            String json = """
                {
                  "success": true,
                  "message": "Your message has been recorded.",
                  "timestamp": "%s"
                }
                """.formatted(Instant.now());

            sendJsonResponse(exchange, 200, json);
        }
    }

    // 7. Donation Handler (POST /api/donate)
    static class DonateHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                setCorsHeaders(exchange);
                exchange.sendResponseHeaders(204, -1);
                return;
            }

            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
                return;
            }

            String body;
            try { body = readRequestBody(exchange); }
            catch (IOException e) { sendJsonResponse(exchange, 413, "{\"success\":false,\"message\":\"Submission is too large.\"}"); return; }
            String amountText = jsonNumber(body, "amount");
            double amount;
            try { amount = Double.parseDouble(amountText); }
            catch (RuntimeException e) { sendJsonResponse(exchange, 400, "{\"success\":false,\"message\":\"Enter a valid donation amount.\"}"); return; }
            if (!isJsonRequest(exchange) || !validJsonObject(body) || !Double.isFinite(amount) || amount < 5 || amount > 1_000_000 || amount % 5 != 0
                    || !validEmail(jsonString(body, "donorEmail")) || !validField(body, "donorName", 1, 120)
                    || !"one-time".equals(jsonString(body, "frequency")) && !"monthly".equals(jsonString(body, "frequency"))
                    || !"USD".equals(jsonString(body, "currency")) && !"INR".equals(jsonString(body, "currency"))) {
                sendJsonResponse(exchange, 400, "{\"success\":false,\"message\":\"Donation request details are invalid.\"}"); return;
            }
            String requestId = "AYUSH-" + UUID.randomUUID();
            String recordedAt = Instant.now().toString();
            String storedRecord = body.trim().substring(0, body.trim().length() - 1)
                    + ",\"requestId\":\"" + requestId + "\",\"status\":\"PENDING_PAYMENT\",\"timestamp\":\"" + recordedAt + "\"}";
            if (!appendToFile("donations.jsonl", storedRecord)) { sendJsonResponse(exchange, 500, "{\"success\":false,\"message\":\"Donation request storage is unavailable. Please try again later.\"}"); return; }

            String json = """
                {
                  "success": true,
                                    "requestId": "%s",
                                    "message": "Your donation request has been recorded. No payment has been collected.",
                                    "status": "PENDING_PAYMENT",
                  "timestamp": "%s"
                }
                                """.formatted(requestId, Instant.now());

            sendJsonResponse(exchange, 200, json);
        }
    }

    private static String payuKey() { return System.getenv().getOrDefault("PAYU_KEY", "").trim(); }
    private static String payuSalt() { return System.getenv().getOrDefault("PAYU_SALT", "").trim(); }
    private static boolean payuConfigured() { return !payuKey().isEmpty() && !payuSalt().isEmpty() && !payuApiBase().isEmpty(); }
    private static String payuApiBase() {
        String configured = System.getenv().getOrDefault("PAYU_API_BASE_URL", "").trim();
        if (!configured.isEmpty()) return configured.replaceAll("/+$", "");
        String mode = System.getenv().getOrDefault("PAYU_MODE", "test").trim();
        if ("live".equalsIgnoreCase(mode)) return "https://secure.payu.in";
        if ("test".equalsIgnoreCase(mode)) return "https://test.payu.in";
        return "";
    }
    private static String publicApiBase() {
        String configured = System.getenv().getOrDefault("PUBLIC_API_URL", "").trim().replaceAll("/+$", "");
        if (!configured.isEmpty()) return configured;
        if ("localhost".equalsIgnoreCase(System.getenv().getOrDefault("HOSTNAME", ""))) return "http://localhost:8085";
        return "";
    }
    private static String payuHash(String input) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-512").digest(input.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
    }
    private static String formEncode(String value) { return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8); }
    private static final HttpClient PAYMENT_HTTP = HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(10)).build();

    static class PaymentConfigHandler implements HttpHandler {
        @Override public void handle(HttpExchange ex) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) { setCorsHeaders(ex); ex.sendResponseHeaders(204, -1); return; }
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) { sendJsonResponse(ex, 405, "{\"success\":false}"); return; }
            sendJsonResponse(ex, 200, "{\"success\":true,\"enabled\":" + payuConfigured() + "}");
        }
    }

    static class PaymentOrderHandler implements HttpHandler {
        @Override public void handle(HttpExchange ex) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) { setCorsHeaders(ex); ex.sendResponseHeaders(204, -1); return; }
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { sendJsonResponse(ex, 405, "{\"success\":false,\"message\":\"Method not allowed.\"}"); return; }
            if (!payuConfigured() || publicApiBase().isEmpty()) { sendJsonResponse(ex, 503, "{\"success\":false,\"message\":\"PayU is not configured yet. Ask the website administrator to add PayU credentials and the public API URL.\"}"); return; }
            String body;
            try { body = readRequestBody(ex); } catch (IOException e) { sendJsonResponse(ex, 413, "{\"success\":false,\"message\":\"Request too large.\"}"); return; }
            BigDecimal amount;
            try { amount = new BigDecimal(jsonNumber(body, "amount")); } catch (Exception e) { sendJsonResponse(ex, 400, "{\"success\":false,\"message\":\"Enter a valid amount.\"}"); return; }
            String currency = jsonString(body, "currency"), frequency = jsonString(body, "frequency");
            String name = jsonString(body, "donorName"), email = jsonString(body, "donorEmail"), phone = jsonString(body, "donorPhone"), cause = jsonString(body, "cause");
            if (!isJsonRequest(ex) || !validJsonObject(body) || amount.scale() > 0 || amount.compareTo(BigDecimal.ONE) < 0 || amount.compareTo(new BigDecimal("1000000")) > 0
                    || !"INR".equals(currency) || !"one-time".equals(frequency)
                    || !validField(body, "donorName", 1, 120) || !validEmail(email) || !validDonationPhone(phone) || cause == null || cause.length() > 120) {
                sendJsonResponse(ex, 400, "{\"success\":false,\"message\":\"Enter valid details for a one-time INR donation. Monthly donations are coming soon.\"}"); return;
            }
            long minor;
            try { minor = amount.movePointRight(2).longValueExact(); } catch (ArithmeticException e) { sendJsonResponse(ex, 400, "{\"success\":false,\"message\":\"Amount is invalid.\"}"); return; }
            String requestId = "AYUSH-" + UUID.randomUUID();
            String txnId = UUID.randomUUID().toString().replace("-", "");
            String amountText = amount.setScale(2).toPlainString();
            String productInfo = "Ayush NGO Donation";
            String hashInput = payuKey() + "|" + txnId + "|" + amountText + "|" + productInfo + "|" + name + "|" + email
                    + "|||||||||||" + payuSalt();
            try {
                String hash = payuHash(hashInput);
                String callback = publicApiBase() + "/api/payment/return";
                String record = "{\"requestId\":" + AuthHandler.quote(requestId) + ",\"donorName\":" + AuthHandler.quote(name) + ",\"donorEmail\":" + AuthHandler.quote(email) + ",\"donorPhone\":" + AuthHandler.quote(phone)
                        + ",\"cause\":" + AuthHandler.quote(cause) + ",\"amount\":" + amount.toPlainString() + ",\"currency\":" + AuthHandler.quote(currency)
                        + ",\"frequency\":\"one-time\",\"status\":\"PENDING_PAYMENT\",\"payuTxnId\":" + AuthHandler.quote(txnId) + ",\"timestamp\":" + AuthHandler.quote(Instant.now().toString()) + "}";
                if (!appendToFile("donations.jsonl", record)) { sendJsonResponse(ex, 500, "{\"success\":false,\"message\":\"Could not save donation request.\"}"); return; }
                String fields = "{\"key\":" + AuthHandler.quote(payuKey()) + ",\"txnid\":" + AuthHandler.quote(txnId) + ",\"amount\":" + AuthHandler.quote(amountText)
                        + ",\"productinfo\":" + AuthHandler.quote(productInfo) + ",\"firstname\":" + AuthHandler.quote(name) + ",\"email\":" + AuthHandler.quote(email)
                        + ",\"phone\":" + AuthHandler.quote(phone) + ",\"surl\":" + AuthHandler.quote(callback) + ",\"furl\":" + AuthHandler.quote(callback)
                        + ",\"hash\":" + AuthHandler.quote(hash) + "}";
                sendJsonResponse(ex, 200, "{\"success\":true,\"requestId\":" + AuthHandler.quote(requestId) + ",\"payuUrl\":" + AuthHandler.quote(payuApiBase() + "/_payment") + ",\"fields\":" + fields + "}");
            } catch (Exception e) { sendJsonResponse(ex, 500, "{\"success\":false,\"message\":\"Could not prepare the secure PayU checkout. Please try again.\"}"); }
        }
    }

    private static boolean validDonationPhone(String phone) {
        return phone != null && phone.length() >= 7 && phone.length() <= 20 && phone.matches("[+0-9(). -]+")
                && phone.replaceAll("\\D", "").length() >= 7;
    }

    static class PaymentReturnHandler implements HttpHandler {
        @Override public void handle(HttpExchange ex) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) { setCorsHeaders(ex); ex.sendResponseHeaders(204, -1); return; }
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { sendHtmlResponse(ex, 405, "Payment response missing", false); return; }
            if (!payuConfigured()) { sendHtmlResponse(ex, 503, "PayU is not configured", false); return; }
            String body;
            try { body = readRequestBody(ex); } catch (IOException e) { sendHtmlResponse(ex, 413, "Payment response was too large", false); return; }
            try {
                Map<String, String> fields = parseForm(body);
                String txnId = fields.get("txnid"), suppliedHash = fields.get("hash");
                String record = findDonationRecordByTxnId(txnId);
                if (record == null || suppliedHash == null || !payuKey().equals(fields.get("key"))
                        || !new BigDecimal(jsonNumber(record, "amount")).setScale(2).toPlainString().equals(fields.get("amount"))
                        || !"Ayush NGO Donation".equals(fields.get("productinfo"))
                        || !emptyIfNull(jsonString(record, "donorName")).equals(fields.get("firstname"))
                        || !emptyIfNull(jsonString(record, "donorEmail")).equals(fields.get("email"))) {
                    sendHtmlResponse(ex, 400, "Payment details could not be verified", false); return;
                }
                String status = fields.getOrDefault("status", "");
                String reverse = payuSalt() + "|" + status + "||||||" + emptyIfNull(fields.get("udf5")) + "|" + emptyIfNull(fields.get("udf4"))
                        + "|" + emptyIfNull(fields.get("udf3")) + "|" + emptyIfNull(fields.get("udf2")) + "|" + emptyIfNull(fields.get("udf1"))
                        + "|" + emptyIfNull(fields.get("email")) + "|" + emptyIfNull(fields.get("firstname")) + "|" + emptyIfNull(fields.get("productinfo"))
                        + "|" + emptyIfNull(fields.get("amount")) + "|" + emptyIfNull(txnId) + "|" + emptyIfNull(fields.get("key"));
                String additional = fields.get("additional_charges");
                if (additional != null && !additional.isBlank()) reverse = additional + "|" + reverse;
                String expected = payuHash(reverse);
                if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), suppliedHash.getBytes(StandardCharsets.US_ASCII))) {
                    sendHtmlResponse(ex, 400, "PayU payment response signature is invalid", false); return;
                }
                boolean paid = "success".equalsIgnoreCase(status) && "captured".equalsIgnoreCase(fields.get("unmappedstatus"));
                String paymentId = fields.getOrDefault("mihpayid", "");
                if (paid && !markDonationPaidByTxnId(txnId, paymentId)) { sendHtmlResponse(ex, 500, "Could not save verified payment", false); return; }
                if (!paid) markDonationFailedByTxnId(txnId);
                String requestId = jsonString(record, "requestId");
                String redirect = FRONTEND_ORIGIN.replaceAll("/+$", "") + "/index.html?donation=" + (paid ? "success" : "failed") + "&requestId=" + formEncode(requestId)
                        + "&amount=" + formEncode(jsonNumber(record, "amount"));
                ex.getResponseHeaders().set("Location", redirect);
                ex.sendResponseHeaders(303, -1);
            } catch (Exception e) { sendHtmlResponse(ex, 500, "Could not verify PayU payment response", false); }
        }
    }

    private static String emptyIfNull(String value) { return value == null ? "" : value; }
    private static Map<String, String> parseForm(String body) {
        Map<String, String> values = new java.util.HashMap<>();
        for (String pair : body.split("&")) {
            int split = pair.indexOf('=');
            try { values.put(URLDecoder.decode(split < 0 ? pair : pair.substring(0, split), StandardCharsets.UTF_8), URLDecoder.decode(split < 0 ? "" : pair.substring(split + 1), StandardCharsets.UTF_8)); }
            catch (IllegalArgumentException ignored) { }
        }
        return values;
    }
    private static void sendHtmlResponse(HttpExchange ex, int status, String message, boolean success) throws IOException {
        String color = success ? "#167d3b" : "#b42318";
        String html = "<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'><title>Ayush NGO Payment</title><main style='font:16px system-ui;max-width:560px;margin:12vh auto;padding:32px;border:1px solid #ddd;border-radius:16px'><h1 style='color:" + color + "'>" + message + "</h1><p>You can return to the Ayush NGO website.</p><a href='" + FRONTEND_ORIGIN + "'>Return to website</a></main>";
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) { out.write(bytes); }
    }
    private static String findDonationRecordByTxnId(String txnId) {
        if (txnId == null) return null;
        for (String row : databaseRecords("donations")) if (txnId.equals(jsonString(row, "payuTxnId"))) return row;
        return null;
    }
    private static synchronized boolean markDonationPaidByTxnId(String txnId, String paymentId) {
        return updateDonationByTxnId(txnId, paymentId, true);
    }
    private static synchronized void markDonationFailedByTxnId(String txnId) {
        updateDonationByTxnId(txnId, "", false);
    }
    private static boolean updateDonationByTxnId(String txnId, String paymentId, boolean paid) {
        if (txnId == null) return false;
        synchronized (DATABASE_LOCK) {
            try (Connection connection = databaseConnection()) {
                connection.setAutoCommit(false);
                try {
                    long recordId = -1;
                    String record = null;
                    try (PreparedStatement query = connection.prepareStatement("SELECT id,payload FROM app_records WHERE category='donations' ORDER BY id"); ResultSet rows = query.executeQuery()) {
                        while (rows.next()) {
                            String row = rows.getString("payload");
                            if (txnId.equals(jsonString(row, "payuTxnId"))) { recordId = rows.getLong("id"); record = row; break; }
                        }
                    }
                    if (record == null) { connection.commit(); return false; }
                    String status = jsonString(record, "status");
                    if (paid && "SUCCEEDED".equals(status)) { connection.commit(); return true; }
                    if (!paid && !"PENDING_PAYMENT".equals(status)) { connection.commit(); return false; }
                    String updated = record.substring(0, record.length() - 1) + (paid
                            ? ",\"status\":\"SUCCEEDED\",\"paymentId\":" + AuthHandler.quote(paymentId) + ",\"paidAt\":" + AuthHandler.quote(Instant.now().toString()) + "}"
                            : ",\"status\":\"FAILED\"}");
                    try (PreparedStatement update = connection.prepareStatement("UPDATE app_records SET payload=? WHERE id=?")) {
                        update.setString(1, updated);
                        update.setLong(2, recordId);
                        boolean changed = update.executeUpdate() == 1;
                        connection.commit();
                        return changed;
                    }
                } catch (Exception e) { connection.rollback(); return false; }
            } catch (SQLException e) { return false; }
        }
    }

    // 8. Volunteer Handler (POST /api/volunteer)
    static class VolunteerHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                setCorsHeaders(exchange);
                exchange.sendResponseHeaders(204, -1);
                return;
            }

            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
                return;
            }

            String body;
            try { body = readRequestBody(exchange); }
            catch (IOException e) { sendJsonResponse(exchange, 413, "{\"success\":false,\"message\":\"Submission is too large.\"}"); return; }
            if (!isJsonRequest(exchange) || !validJsonObject(body) || !validEmail(jsonString(body, "email"))
                    || !validField(body, "name", 1, 120) || !validField(body, "phone", 5, 40)
                    || !validField(body, "city", 1, 120)) {
                sendJsonResponse(exchange, 400, "{\"success\":false,\"message\":\"Enter valid volunteer contact details.\"}"); return;
            }
            if (!appendToFile("volunteers.jsonl", body)) { sendJsonResponse(exchange, 500, "{\"success\":false,\"message\":\"Application storage is unavailable. Please try again later.\"}"); return; }

            String json = """
                {
                  "success": true,
                  "message": "Welcome to our volunteer community! We have received your application.",
                  "timestamp": "%s"
                }
                """.formatted(Instant.now());

            sendJsonResponse(exchange, 200, json);
        }
    }

    // 9. Newsletter Subscription Handler
    static class NewsletterHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                setCorsHeaders(exchange);
                exchange.sendResponseHeaders(204, -1);
                return;
            }

            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 405, "{\"success\":false,\"message\":\"Method Not Allowed\"}");
                return;
            }

            String body;
            try { body = readRequestBody(exchange); }
            catch (IOException e) { sendJsonResponse(exchange, 413, "{\"success\":false,\"message\":\"Submission is too large.\"}"); return; }
            if (!isJsonRequest(exchange) || !validJsonObject(body) || !validEmail(jsonString(body, "email"))) {
                sendJsonResponse(exchange, 400, "{\"success\":false,\"message\":\"Enter a valid email address.\"}");
                return;
            }

            if (!appendToFile("newsletter.jsonl", body)) { sendJsonResponse(exchange, 500, "{\"success\":false,\"message\":\"Subscription storage is unavailable. Please try again later.\"}"); return; }
            sendJsonResponse(exchange, 201, "{\"success\":true,\"message\":\"Your newsletter signup request has been recorded.\"}");
        }
    }

    private record AuthSession(String email, String csrf, long expiresAt) { }
    private record Account(String email, String fullName, String phone, String address, byte[] salt, byte[] passwordHash) { }

    static class AuthHandler implements HttpHandler {
        private static final int PASSWORD_ITERATIONS = 210_000;

        @Override public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            if ("OPTIONS".equalsIgnoreCase(method)) { setCorsHeaders(exchange); exchange.sendResponseHeaders(204, -1); return; }
            if ("GET".equalsIgnoreCase(method) && path.equals("/api/auth/csrf")) { csrf(exchange); return; }
            if ("GET".equalsIgnoreCase(method) && path.equals("/api/auth/options")) { sendJsonResponse(exchange, 200, "{\"success\":true,\"googleEnabled\":false}"); return; }
            if ("GET".equalsIgnoreCase(method) && path.equals("/api/auth/me")) { me(exchange); return; }
            if ("GET".equalsIgnoreCase(method) && path.equals("/api/profile/me")) { profile(exchange); return; }
            if ("GET".equalsIgnoreCase(method) && (path.equals("/api/donations/me") || path.equals("/api/donations/me/summary"))) { donations(exchange, path); return; }

            if (!("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method))) { sendJsonResponse(exchange, 405, "{\"success\":false,\"message\":\"Method not allowed.\"}"); return; }
            AuthSession session = session(exchange);
            if (session == null || session.expiresAt() < System.currentTimeMillis()
                    || !session.csrf().equals(exchange.getRequestHeaders().getFirst("X-XSRF-TOKEN"))) {
                sendJsonResponse(exchange, 403, "{\"success\":false,\"message\":\"Session expired. Refresh and try again.\"}"); return;
            }
            String body;
            try { body = readRequestBody(exchange); }
            catch (IOException e) { sendJsonResponse(exchange, 413, "{\"success\":false,\"message\":\"Request is too large.\"}"); return; }
            if (!isJsonRequest(exchange) || !validJsonObject(body)) { sendJsonResponse(exchange, 400, "{\"success\":false,\"message\":\"Invalid request.\"}"); return; }
            if (path.equals("/api/auth/register") && "POST".equalsIgnoreCase(method)) { register(exchange, body); return; }
            if (path.equals("/api/auth/login") && "POST".equalsIgnoreCase(method)) { login(exchange, body, session); return; }
            if (path.equals("/api/auth/change-password") && "POST".equalsIgnoreCase(method)) { changePassword(exchange, body, session); return; }
            if (path.equals("/api/auth/logout") && "POST".equalsIgnoreCase(method)) { logout(exchange); return; }
            if (path.equals("/api/profile/me") && "PUT".equalsIgnoreCase(method)) { updateProfile(exchange, body, session); return; }
            sendJsonResponse(exchange, 404, "{\"success\":false,\"message\":\"Account endpoint not found.\"}");
        }

        private void csrf(HttpExchange ex) throws IOException {
            String id = cookie(ex, "AYUSH_SESSION");
            AuthSession old = id == null ? null : AUTH_SESSIONS.get(id);
            if (old == null || old.expiresAt() < System.currentTimeMillis()) {
                id = randomToken(); old = new AuthSession(null, randomToken(), System.currentTimeMillis() + 30 * 60_000L);
                AUTH_SESSIONS.put(id, old);
                ex.getResponseHeaders().add("Set-Cookie", "AYUSH_SESSION=" + id + "; Path=/; HttpOnly; SameSite=Lax; Max-Age=1800");
            }
            sendJsonResponse(ex, 200, "{\"success\":true,\"token\":" + quote(old.csrf()) + "}");
        }

        private void me(HttpExchange ex) throws IOException {
            AuthSession s = session(ex);
            if (s == null || s.email() == null || s.expiresAt() < System.currentTimeMillis()) { sendJsonResponse(ex, 401, "{\"success\":false,\"message\":\"Sign in to continue.\"}"); return; }
            Account a = find(s.email());
            if (a == null) { sendJsonResponse(ex, 401, "{\"success\":false,\"message\":\"Sign in to continue.\"}"); return; }
            sendJsonResponse(ex, 200, "{\"success\":true,\"user\":" + userJson(a) + "}");
        }

        private void profile(HttpExchange ex) throws IOException { me(ex); }

        private void donations(HttpExchange ex, String path) throws IOException {
            AuthSession s = session(ex);
            if (s == null || s.email() == null || s.expiresAt() < System.currentTimeMillis()) { sendJsonResponse(ex, 401, "{\"success\":false,\"message\":\"Sign in to view donation history.\"}"); return; }
            Account account = find(s.email());
            if (account == null) { sendJsonResponse(ex, 401, "{\"success\":false,\"message\":\"Sign in to view donation history.\"}"); return; }
            List<DonationRecord> records = accountDonations(account.email());
            if (path.endsWith("/summary")) { sendJsonResponse(ex, 200, donationSummary(records)); return; }
            String items = records.stream().map(DonationRecord::json).collect(java.util.stream.Collectors.joining(","));
            sendJsonResponse(ex, 200, "{\"success\":true,\"items\":[" + items + "]}");
        }

        private record DonationRecord(String json, String status, String currency, java.math.BigDecimal amount, java.time.Instant createdAt) { }

        private static List<DonationRecord> accountDonations(String email) {
            List<DonationRecord> records = new java.util.ArrayList<>();
            for (String line : databaseRecords("donations")) {
                try {
                    if (!email.equalsIgnoreCase(jsonString(line, "donorEmail"))) continue;
                    String currency = jsonString(line, "currency");
                    String frequency = jsonString(line, "frequency");
                    String cause = jsonString(line, "cause");
                    String requestId = jsonString(line, "requestId");
                    String status = jsonString(line, "status");
                    java.math.BigDecimal amount = new java.math.BigDecimal(jsonNumber(line, "amount"));
                    java.time.Instant createdAt;
                    try { createdAt = java.time.Instant.parse(jsonString(line, "timestamp")); } catch (Exception ignored) { createdAt = java.time.Instant.EPOCH; }
                    String item = "{\"id\":" + quote(requestId == null ? "" : requestId) + ",\"createdAt\":" + quote(createdAt.toString())
                            + ",\"projectName\":" + quote(cause == null ? "General" : cause) + ",\"amount\":" + amount.toPlainString()
                            + ",\"currency\":" + quote(currency == null ? "INR" : currency) + ",\"frequency\":" + quote(frequency == null ? "one-time" : frequency)
                            + ",\"status\":" + quote(status == null ? "PENDING_PAYMENT" : status) + "}";
                    records.add(new DonationRecord(item, status == null ? "PENDING_PAYMENT" : status, currency == null ? "INR" : currency, amount, createdAt));
                } catch (RuntimeException ignored) { /* Skip malformed or legacy donation rows. */ }
            }
            records.sort(java.util.Comparator.comparing(DonationRecord::createdAt).reversed());
            return records;
        }

        private static String donationSummary(List<DonationRecord> records) {
            Map<String, java.math.BigDecimal> totals = new java.util.TreeMap<>();
            Map<String, java.math.BigDecimal> monthly = new java.util.TreeMap<>();
            List<DonationRecord> successful = records.stream().filter(r -> "SUCCEEDED".equalsIgnoreCase(r.status())).toList();
            for (DonationRecord r : successful) {
                totals.merge(r.currency(), r.amount(), java.math.BigDecimal::add);
                String month = r.createdAt().atZone(java.time.ZoneOffset.UTC).toLocalDate().withDayOfMonth(1).toString().substring(0, 7);
                monthly.merge(month + "|" + r.currency(), r.amount(), java.math.BigDecimal::add);
            }
            String totalJson = totals.entrySet().stream().map(e -> "{\"currency\":" + quote(e.getKey()) + ",\"total\":" + e.getValue().toPlainString() + "}").collect(java.util.stream.Collectors.joining(","));
            String monthlyJson = monthly.entrySet().stream().map(e -> { String[] key = e.getKey().split("\\|", 2); return "{\"month\":" + quote(key[0]) + ",\"currency\":" + quote(key[1]) + ",\"total\":" + e.getValue().toPlainString() + "}"; }).collect(java.util.stream.Collectors.joining(","));
            DonationRecord recent = successful.isEmpty() ? null : successful.get(0);
            return "{\"success\":true,\"successfulTotals\":[" + totalJson + "],\"successfulCount\":" + successful.size()
                    + ",\"mostRecentAmount\":" + (recent == null ? "null" : quote(recent.amount().toPlainString()))
                    + ",\"mostRecentCurrency\":" + (recent == null ? "null" : quote(recent.currency()))
                    + ",\"mostRecentAt\":" + (recent == null ? "null" : quote(recent.createdAt().toString())) + ",\"monthly\":[" + monthlyJson + "]}";
        }

        private void register(HttpExchange ex, String body) throws IOException {
            String email = norm(jsonString(body, "email"));
            String name = jsonString(body, "fullName");
            String phone = jsonString(body, "phone");
            String password = jsonString(body, "password");
            if (!validEmail(email) || name == null || name.isBlank() || name.length() > 120 || password == null
                    || !password.matches("(?s)(?=.*[a-z])(?=.*[A-Z])(?=.*\\d)(?=.*[^A-Za-z\\d]).{12,72}")) {
                sendJsonResponse(ex, 400, "{\"success\":false,\"message\":\"Use a valid name and email, and a password with 12+ characters, uppercase, lowercase, a number, and a symbol.\"}"); return;
            }
            synchronized (AuthHandler.class) {
                if (find(email) != null) { sendJsonResponse(ex, 409, "{\"success\":false,\"message\":\"An account with this email already exists. Sign in instead.\"}"); return; }
                byte[] salt = new byte[16]; AUTH_RANDOM.nextBytes(salt);
                Account account = new Account(email, name.trim(), phone == null ? "" : phone, "", salt, derive(password.toCharArray(), salt));
                if (!save(account)) { sendJsonResponse(ex, 500, "{\"success\":false,\"message\":\"Could not save your account. Try again.\"}"); return; }
            }
            sendJsonResponse(ex, 201, "{\"success\":true,\"message\":\"Account created. You can now sign in with your email and password.\"}");
        }

        private void login(HttpExchange ex, String body, AuthSession session) throws IOException {
            String email = norm(jsonString(body, "email"));
            String password = jsonString(body, "password");
            Account a = find(email);
            if (a == null || password == null || !java.security.MessageDigest.isEqual(a.passwordHash(), derive(password.toCharArray(), a.salt()))) {
                sendJsonResponse(ex, 401, "{\"success\":false,\"message\":\"Email or password is incorrect.\"}"); return;
            }
            String id = cookie(ex, "AYUSH_SESSION");
            if (id == null) id = randomToken();
            AUTH_SESSIONS.put(id, new AuthSession(a.email(), session.csrf(), System.currentTimeMillis() + 30 * 60_000L));
            ex.getResponseHeaders().add("Set-Cookie", "AYUSH_SESSION=" + id + "; Path=/; HttpOnly; SameSite=Lax; Max-Age=1800");
            sendJsonResponse(ex, 200, "{\"success\":true,\"user\":" + userJson(a) + "}");
        }

        private void logout(HttpExchange ex) throws IOException {
            String id = cookie(ex, "AYUSH_SESSION"); if (id != null) AUTH_SESSIONS.remove(id);
            ex.getResponseHeaders().add("Set-Cookie", "AYUSH_SESSION=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0");
            sendJsonResponse(ex, 200, "{\"success\":true,\"message\":\"Signed out.\"}");
        }

        private void changePassword(HttpExchange ex, String body, AuthSession session) throws IOException {
            if (session.email() == null) { sendJsonResponse(ex, 401, "{\"success\":false,\"message\":\"Sign in to change your password.\"}"); return; }
            Account old = find(session.email());
            String currentPassword = jsonString(body, "currentPassword");
            String nextPassword = jsonString(body, "newPassword");
            if (old == null || currentPassword == null || nextPassword == null
                    || !java.security.MessageDigest.isEqual(old.passwordHash(), derive(currentPassword.toCharArray(), old.salt()))) {
                sendJsonResponse(ex, 400, "{\"success\":false,\"message\":\"Current password is incorrect.\"}"); return;
            }
            if (!nextPassword.matches("(?s)(?=.*[a-z])(?=.*[A-Z])(?=.*\\d)(?=.*[^A-Za-z\\d]).{12,72}")) {
                sendJsonResponse(ex, 400, "{\"success\":false,\"message\":\"Use 12+ characters with uppercase, lowercase, a number, and a symbol.\"}"); return;
            }
            byte[] salt = new byte[16]; AUTH_RANDOM.nextBytes(salt);
            Account updated = new Account(old.email(), old.fullName(), old.phone(), old.address(), salt, derive(nextPassword.toCharArray(), salt));
            if (!replaceAccount(updated)) { sendJsonResponse(ex, 500, "{\"success\":false,\"message\":\"Could not save the new password.\"}"); return; }
            sendJsonResponse(ex, 200, "{\"success\":true,\"message\":\"Password updated successfully.\"}");
        }

        private static synchronized boolean replaceAccount(Account account) {
            try (Connection connection = databaseConnection(); PreparedStatement update = connection.prepareStatement("UPDATE user_accounts SET encoded=? WHERE email=?")) {
                update.setString(1, encode(account));
                update.setString(2, account.email());
                return update.executeUpdate() == 1;
            } catch (SQLException e) { return false; }
        }

        private void updateProfile(HttpExchange ex, String body, AuthSession s) throws IOException {
            Account old = find(s.email());
            String name = jsonString(body, "fullName");
            if (old == null || name == null || name.isBlank() || name.length() > 120) { sendJsonResponse(ex, 400, "{\"success\":false,\"message\":\"Enter a valid name.\"}"); return; }
            Account next = new Account(old.email(), name.trim(), safe(jsonString(body, "phone")), safe(jsonString(body, "address")), old.salt(), old.passwordHash());
            synchronized (AuthHandler.class) {
                try (Connection connection = databaseConnection(); PreparedStatement update = connection.prepareStatement("UPDATE user_accounts SET encoded=? WHERE email=?")) {
                    update.setString(1, encode(next));
                    update.setString(2, old.email());
                    if (update.executeUpdate() != 1) { sendJsonResponse(ex, 500, "{\"success\":false,\"message\":\"Could not save profile.\"}"); return; }
                } catch (SQLException e) { sendJsonResponse(ex, 500, "{\"success\":false,\"message\":\"Could not save profile.\"}"); return; }
            }
            sendJsonResponse(ex, 200, "{\"success\":true,\"user\":" + userJson(next) + "}");
        }

        private static AuthSession session(HttpExchange ex) { String id = cookie(ex, "AYUSH_SESSION"); return id == null ? null : AUTH_SESSIONS.get(id); }
        private static String cookie(HttpExchange ex, String name) {
            String header = ex.getRequestHeaders().getFirst("Cookie"); if (header == null) return null;
            for (String part : header.split(";")) { String[] pair = part.trim().split("=", 2); if (pair.length == 2 && pair[0].equals(name)) return pair[1]; }
            return null;
        }
        private static String randomToken() { byte[] b = new byte[32]; AUTH_RANDOM.nextBytes(b); return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }
        private static byte[] derive(char[] password, byte[] salt) {
            try { PBEKeySpec spec = new PBEKeySpec(password, salt, PASSWORD_ITERATIONS, 256); byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); spec.clearPassword(); java.util.Arrays.fill(password, '\0'); return key; }
            catch (Exception e) { throw new IllegalStateException("Password hashing is unavailable", e); }
        }
        private static synchronized Account find(String email) {
            if (email == null) return null;
            try (Connection connection = databaseConnection(); PreparedStatement query = connection.prepareStatement("SELECT encoded FROM user_accounts WHERE email=?")) {
                query.setString(1, email);
                try (ResultSet row = query.executeQuery()) { if (row.next()) return decode(row.getString(1)); }
            } catch (Exception e) { System.err.println("Could not read the account database."); }
            return null;
        }
        private static boolean save(Account a) {
            try (Connection connection = databaseConnection(); PreparedStatement insert = connection.prepareStatement("INSERT INTO user_accounts(email,encoded) VALUES(?,?)")) {
                insert.setString(1, a.email());
                insert.setString(2, encode(a));
                return insert.executeUpdate() == 1;
            } catch (SQLException e) { return false; }
        }
        private static String encode(Account a) { return String.join("\t", b64(a.email()), b64(a.fullName()), b64(a.phone()), b64(a.address()), HexFormat.of().formatHex(a.salt()), HexFormat.of().formatHex(a.passwordHash())); }
        private static Account decode(String line) { String[] p = line.replaceFirst("^\\uFEFF", "").split("\\t", -1); if (p.length != 6) throw new IllegalArgumentException("Invalid account row"); return new Account(unb64(p[0]), unb64(p[1]), unb64(p[2]), unb64(p[3]), HexFormat.of().parseHex(p[4]), HexFormat.of().parseHex(p[5])); }
        private static String b64(String v) { return Base64.getUrlEncoder().withoutPadding().encodeToString(safe(v).getBytes(StandardCharsets.UTF_8)); }
        private static String unb64(String v) { return new String(Base64.getUrlDecoder().decode(v), StandardCharsets.UTF_8); }
        private static String safe(String s) { return s == null ? "" : s.trim(); }
        private static String norm(String s) { return s == null ? null : s.trim().toLowerCase(Locale.ROOT); }
        private static String userJson(Account a) { return "{\"email\":" + quote(a.email()) + ",\"fullName\":" + quote(a.fullName()) + ",\"phone\":" + quote(a.phone()) + ",\"address\":" + quote(a.address()) + ",\"emailVerified\":false}"; }
        private static String quote(String s) { return "\"" + safe(s).replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\""; }

    }

    // 10. Static File Server Handler
    static class StaticFileHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJsonResponse(exchange, 405, "{\"success\":false,\"message\":\"Method Not Allowed\"}");
                return;
            }
            String pathStr = exchange.getRequestURI().getPath();
            if (pathStr.equals("/") || pathStr.isEmpty()) {
                pathStr = "/index.html";
            }

            if (pathStr.startsWith("/")) {
                pathStr = pathStr.substring(1);
            }

            Path requestedFile = WEB_ROOT.resolve(pathStr).normalize();
            String relativePath = WEB_ROOT.relativize(requestedFile).toString().replace('\\', '/');
            boolean allowedPath = relativePath.matches("[A-Za-z0-9._-]+\\.html")
                    || relativePath.matches("css/[A-Za-z0-9._-]+\\.css")
                    || relativePath.matches("js/[A-Za-z0-9._-]+\\.js");

            if (!allowedPath || !requestedFile.startsWith(WEB_ROOT) || !Files.exists(requestedFile) || Files.isDirectory(requestedFile)) {
                String notFound = "<h1>404 Not Found</h1><p>The requested file does not exist.</p>";
                exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
                exchange.sendResponseHeaders(404, notFound.length());
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(notFound.getBytes(StandardCharsets.UTF_8));
                }
                return;
            }

            String mimeType = Files.probeContentType(requestedFile);
            if (mimeType == null) {
                if (pathStr.endsWith(".css")) mimeType = "text/css";
                else if (pathStr.endsWith(".js")) mimeType = "application/javascript";
                else if (pathStr.endsWith(".html")) mimeType = "text/html";
                else mimeType = "application/octet-stream";
            }

            exchange.getResponseHeaders().set("Content-Type", mimeType + "; charset=UTF-8");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.getResponseHeaders().set("Referrer-Policy", "strict-origin-when-cross-origin");
            byte[] fileBytes = Files.readAllBytes(requestedFile);
            exchange.sendResponseHeaders(200, fileBytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(fileBytes);
            }
        }
    }
}
