import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpExchange;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

/**
 * WhatsAppBotSingleFile.java
 * Single-file demo chatbot Java untuk WhatsApp (20 fitur).
 *
 * Requirements: Java 17+
 *
 * How to run:
 * javac WhatsAppBotSingleFile.java
 * java WhatsAppBotSingleFile
 *
 * Edit constants WHATSAPP_TOKEN and PHONE_NUMBER_ID untuk mengaktifkan pengiriman via WhatsApp Cloud API.
 *
 * NOTE: This is a demo monolithic file on purpose — for learning/testing.
 */
public class WhatsAppBotSingleFile {

    // ---------- CONFIG ----------
    private static final String WHATSAPP_TOKEN = "REPLACE_WITH_YOUR_TOKEN"; // <-- isi kalau mau kirim nyata
    private static final String PHONE_NUMBER_ID = "REPLACE_WITH_PHONE_NUMBER_ID"; // <-- isi kalau mau kirim nyata
    private static final String WHATSAPP_API_BASE = "https://graph.facebook.com/v17.0/"; // adjust version if needed

    // Webhook server config (untuk menerima notifikasi dari WhatsApp Cloud API)
    private static final int WEBHOOK_PORT = 8080;
    private static final String VERIFY_TOKEN = "my_verify_token"; // buat verifikasi webhook

    // Storage files (sederhana)
    private static final Path CHAT_LOG = Paths.get("chats.log");
    private static final Path USER_DB = Paths.get("users.db"); // very simple file storage
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss");

    // In-memory structures
    private static final Map<String, UserSession> sessions = new ConcurrentHashMap<>();
    private static final Map<String, String> faq = new HashMap<>();
    private static final Map<String, String[]> templates = new HashMap<>();
    private static final Map<String, Integer> analyticsKeywordCount = new ConcurrentHashMap<>();
    private static final Set<String> admins = ConcurrentHashMap.newKeySet();

    // Scheduler
    private static final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(4);

    // HTTP client
    private static final HttpClient httpClient = HttpClient.newHttpClient();

    // Random for canned AI
    private static final Random rand = new Random();

    // ---------------------------

    public static void main(String[] args) throws Exception {
        System.out.println("Starting WhatsAppBotSingleFile...");
        initFaqAndTemplates();
        loadUserDb();
        startWebhookServer(); // fitur webhook (menerima pesan dari WhatsApp Cloud API)
        startReminderScheduler(); // fitur scheduler/reminder

        // Tambahkan satu admin default (untuk fitur broadcast)
        admins.add("admin:081234567890"); // ganti jika perlu

        // Console interface untuk testing / simulasi
        consoleLoop();
    }

    // ------------------------------
    // Initialization helpers
    // ------------------------------
    private static void initFaqAndTemplates() {
        faq.put("jam buka", "Kami buka setiap hari pukul 08.00 – 20.00.");
        faq.put("alamat", "Kantor kami di Jl. Contoh No.1, Jakarta.");
        faq.put("harga", "Harga produk mulai dari Rp50.000.");
        faq.put("cara pesan", "Ketik 'pesan' lalu nama produk dan jumlah.");

        templates.put("order_update", new String[] {
                "Halo {name}, pesanan {order_id} sedang diproses.",
                "Halo {name}, pesanan {order_id} telah dikirim. Resi: {tracking}"
        });
    }

    private static void loadUserDb() {
        if (Files.exists(USER_DB)) {
            try (BufferedReader r = Files.newBufferedReader(USER_DB)) {
                String line;
                while ((line = r.readLine()) != null) {
                    // simple format: phone|name|lang|role
                    String[] parts = line.split("\\|", -1);
                    if (parts.length >= 4) {
                        UserSession u = new UserSession(parts[0], parts[1], parts[2], parts[3]);
                        sessions.put(parts[0], u);
                    }
                }
                System.out.println("Loaded users: " + sessions.size());
            } catch (IOException e) {
                System.err.println("Failed to load user DB: " + e.getMessage());
            }
        }
    }

    private static void saveUserDb() {
        try (BufferedWriter w = Files.newBufferedWriter(USER_DB, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
            for (UserSession u : sessions.values()) {
                w.write(String.join("|", u.phone, u.name == null ? "" : u.name, u.lang == null ? "id" : u.lang, u.role == null ? "user" : u.role));
                w.newLine();
            }
        } catch (IOException e) {
            System.err.println("Failed to save user DB: " + e.getMessage());
        }
    }

    // ------------------------------
    // Console loop: simulate incoming messages
    // ------------------------------
    private static void consoleLoop() {
        try (Scanner sc = new Scanner(System.in)) {
            System.out.println("Console mode: Ketik 'help' untuk menu. Format pengiriman: <phone> message");
            while (true) {
                System.out.print("> ");
                String line = sc.nextLine();
                if (line == null || line.trim().isEmpty()) continue;
                if (line.equalsIgnoreCase("exit")) {
                    shutdown();
                    break;
                }
                if (line.equalsIgnoreCase("help")) {
                    printHelp();
                    continue;
                }
                // special admin broadcast command: broadcast|adminPhone|message
                if (line.startsWith("broadcast|")) {
                    String[] p = line.split("\\|", 3);
                    if (p.length == 3) {
                        handleBroadcast(p[1], p[2]);
                    } else {
                        System.out.println("Format broadcast salah. broadcast|adminPhone|message");
                    }
                    continue;
                }

                // Expected: "<phone> message..."
                int sp = line.indexOf(' ');
                if (sp <= 0) {
                    System.out.println("Format salah. Contoh: 6281234567890 Halo");
                    continue;
                }
                String phone = line.substring(0, sp).trim();
                String message = line.substring(sp + 1).trim();

                // Simulate incoming message from phone
                onIncomingMessage(phone, message);
            }
        }
    }

    private static void printHelp() {
        System.out.println("Commands:");
        System.out.println(" <phone> <message>      -> kirim pesan simulasi dari user");
        System.out.println(" broadcast|adminPhone|message -> kirim broadcast (admin only)");
        System.out.println(" help                   -> tampilkan bantuan");
        System.out.println(" exit                   -> keluar");
    }

    // ------------------------------
    // Webhook server (simple) - menerima POST dari WhatsApp Cloud API
    // ------------------------------
    private static void startWebhookServer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(WEBHOOK_PORT), 0);
            server.createContext("/webhook", (HttpExchange exchange) -> {
                try {
                    if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                        // verification
                        Map<String, String> params = queryToMap(exchange.getRequestURI().getQuery());
                        String mode = params.get("hub.mode");
                        String token = params.get("hub.verify_token");
                        String challenge = params.get("hub.challenge");
                        if ("subscribe".equals(mode) && VERIFY_TOKEN.equals(token)) {
                            byte[] resp = challenge.getBytes(StandardCharsets.UTF_8);
                            exchange.sendResponseHeaders(200, resp.length);
                            exchange.getResponseBody().write(resp);
                            exchange.close();
                            return;
                        } else {
                            exchange.sendResponseHeaders(403, -1);
                            exchange.close();
                            return;
                        }
                    } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                        // For demo, we simply log and parse minimal fields if present.
                        System.out.println("[WEBHOOK] Received: " + body);
                        // attempt to extract sender phone and message (very simple parse)
                        String from = extractBetween(body, "\"from\":\"", "\"");
                        String text = extractBetween(body, "\"text\":", "}") ; // crude
                        if (from != null && !from.isBlank()) {
                            onIncomingMessage(from, text == null ? " " : text.replaceAll("\"", ""));
                        }
                        String resp = "EVENT_RECEIVED";
                        exchange.sendResponseHeaders(200, resp.length());
                        exchange.getResponseBody().write(resp.getBytes(StandardCharsets.UTF_8));
                        exchange.close();
                        return;
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                    exchange.sendResponseHeaders(500, -1);
                    exchange.close();
                }
            });
            server.setExecutor(Executors.newCachedThreadPool());
            server.start();
            System.out.println("Webhook server listening on http://localhost:" + WEBHOOK_PORT + "/webhook");
        } catch (IOException e) {
            System.err.println("Failed to start webhook server: " + e.getMessage());
        }
    }

    // ------------------------------
    // Incoming message handler (core)
    // ------------------------------
    private static void onIncomingMessage(String phone, String message) {
        String trimmed = message == null ? "" : message.trim();
        System.out.println("[IN] " + phone + " -> " + trimmed);
        // load or create session
        UserSession u = sessions.computeIfAbsent(phone, p -> {
            UserSession ns = new UserSession(p, null, "id", "user");
            logEvent("NEW_USER", p, "New session created");
            saveUserDb();
            // 1. Auto Greeting
            sendAsync(phone, localize("greeting", ns.lang, Map.of("name", "Pengguna")));
            return ns;
        });

        logChat(phone, "user", trimmed);

        // 6. Save to analytics keywords (simple split)
        indexKeywords(trimmed);

        // Check admin commands
        if (isAdmin(phone) && trimmed.toLowerCase().startsWith("/admin ")) {
            handleAdminCommand(phone, trimmed.substring(7).trim());
            return;
        }

        // 7. Validation examples (phone number or numeric)
        if (trimmed.matches("^CHECK_PHONE:\\d+$")) {
            String candidate = trimmed.split(":")[1];
            boolean ok = candidate.matches("^62\\d{8,15}$");
            sendAsync(phone, ok ? "Nomor valid" : "Format nomor tidak valid (gunakan kode negara, contoh 628...)");
            return;
        }

        // 4. Help menu
        if (trimmed.equalsIgnoreCase("help") || trimmed.equalsIgnoreCase("menu")) {
            sendAsync(phone, buildHelpText(u.lang));
            return;
        }

        // 5. Exit handling
        if (trimmed.equalsIgnoreCase("bye") || trimmed.equalsIgnoreCase("exit")) {
            sendAsync(phone, localize("bye", u.lang, null));
            return;
        }

        // 2. FAQ (keyword map)
        Optional<String> faqResponse = faq.entrySet().stream()
                .filter(e -> trimmed.toLowerCase().contains(e.getKey()))
                .map(Map.Entry::getValue)
                .findFirst();
        if (faqResponse.isPresent()) {
            delayThenSend(phone, faqResponse.get(), 800);
            return;
        }

        // 3. Keyword detection: if contains 'harga' or 'order' etc.
        if (containsAny(trimmed.toLowerCase(), "harga", "biaya", "tarif")) {
            delayThenSend(phone, "Harga: Rp50.000 (contoh). Ingin pesan? ketik 'pesan <nama produk> <jumlah>'", 700);
            return;
        }

        if (trimmed.toLowerCase().startsWith("pesan ")) {
            // simple order flow - 11. store order in "DB" (simulate)
            String[] parts = trimmed.substring(6).split("\\s+", 2);
            String product = parts.length > 0 ? parts[0] : "produk";
            String qty = parts.length > 1 ? parts[1] : "1";
            String orderId = "ORD" + System.currentTimeMillis() % 100000;
            saveOrder(u.phone, orderId, product, qty);
            sendAsync(phone, "Terima kasih. Pesanan diterima. ID: " + orderId);
            // 10. Send template example (simulated)
            sendTemplateMessage(u.phone, "order_update", Map.of("name", u.name == null ? "Pelanggan" : u.name, "order_id", orderId));
            return;
        }

        // 14. AI / NLP lightweight: intent detection with regex
        String aiFallback = simpleAiResponse(trimmed, u);
        if (aiFallback != null) {
            delayThenSend(phone, aiFallback, 900);
            return;
        }

        // 15. Interactive quick replies simulation
        if (trimmed.equalsIgnoreCase("mulai")) {
            String interactive = "Pilih layanan:\n1. Cek Harga\n2. Hubungi Admin\nKetik 1 atau 2";
            sendInteractive(phone, interactive);
            return;
        }
        if (trimmed.equals("1")) {
            sendAsync(phone, "Harga: Rp50.000 - Rp500.000. Ingin pesan? ketik 'pesan <produk> <jumlah>'");
            return;
        } else if (trimmed.equals("2")) {
            sendAsync(phone, "Menghubungkan ke admin. Mohon tunggu...");
            // simulate transfer / notify admin
            notifyAdmins("User " + phone + " meminta bantuan.");
            return;
        }

        // 18. Payment integration simulation
        if (trimmed.toLowerCase().startsWith("bayar ")) {
            String orderId = trimmed.substring(6).trim();
            String paymentLink = generatePaymentLink(orderId, u.phone);
            sendAsync(phone, "Silakan bayar melalui: " + paymentLink);
            return;
        }

        // 19. Send media (simulation)
        if (trimmed.toLowerCase().startsWith("kirim gambar")) {
            sendMedia(u.phone, "demo-image.jpg", "image/jpeg");
            return;
        }

        // 16. Analytics: respond with stats on request
        if (trimmed.equalsIgnoreCase("stats") && isAdmin(phone)) {
            sendAsync(phone, buildAnalyticsReport());
            return;
        }

        // Default fallback
        sendAsync(phone, "Maaf, saya belum mengerti. Ketik 'help' untuk menu atau 'mulai' untuk opsi.");
    }

    // ------------------------------
    // Utility / Feature helpers
    // ------------------------------
    private static void sendAsync(String to, String text) {
        // 13. simulate human-like delay
        scheduler.schedule(() -> {
            // 12. If real API enabled, call sendWhatsAppApi
            if (!WHATSAPP_TOKEN.equals("REPLACE_WITH_YOUR_TOKEN") && !PHONE_NUMBER_ID.equals("REPLACE_WITH_PHONE_NUMBER_ID")) {
                sendWhatsAppApi(to, text);
            } else {
                // Console output simulation
                System.out.println("[OUT] To " + to + ": " + text);
            }
            logChat(to, "bot", text);
        }, 300 + rand.nextInt(700), TimeUnit.MILLISECONDS);
    }

    private static void delayThenSend(String to, String text, long delayMs) {
        scheduler.schedule(() -> sendAsync(to, text), delayMs, TimeUnit.MILLISECONDS);
    }

    private static void logChat(String phone, String who, String text) {
        String line = String.format("%s | %s | %s | %s%n", LocalDateTime.now().format(DT_FMT), phone, who, text.replace("\n", " "));
        try {
            Files.writeString(CHAT_LOG, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            System.err.println("Failed to write chat log: " + e.getMessage());
        }
    }

    private static void logEvent(String type, String subject, String msg) {
        System.out.println("[EVENT] " + type + " - " + subject + " - " + msg);
    }

    private static void saveOrder(String phone, String orderId, String product, String qty) {
        // 11. Simulate DB write by appending to user DB file
        String line = String.join("|", "ORDER", orderId, phone, product, qty, LocalDateTime.now().format(DT_FMT));
        try {
            Files.writeString(USER_DB, line + System.lineSeparator(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            System.err.println("Failed to save order: " + e.getMessage());
        }
    }

    private static void sendTemplateMessage(String to, String templateName, Map<String, String> params) {
        String[] tpl = templates.get(templateName);
        if (tpl != null && tpl.length > 0) {
            String body = tpl[0];
            for (Map.Entry<String, String> e : params.entrySet()) {
                body = body.replace("{" + e.getKey() + "}", e.getValue());
            }
            sendAsync(to, body);
        } else {
            sendAsync(to, "Template tidak tersedia.");
        }
    }

    private static String localize(String key, String lang, Map<String, String> params) {
        // 9. Multi-language support (very simple)
        Map<String, Map<String, String>> dict = new HashMap<>();
        dict.put("greeting", Map.of("id", "Halo! Selamat datang 👋", "en", "Hello! Welcome 👋"));
        dict.put("bye", Map.of("id", "Terima kasih! Sampai jumpa 👋", "en", "Thanks! Goodbye 👋"));
        String t = dict.getOrDefault(key, Map.of()).getOrDefault(lang, dict.getOrDefault(key, Map.of()).getOrDefault("id", key));
        if (params != null) {
            for (Map.Entry<String, String> e : params.entrySet()) t = t.replace("{" + e.getKey() + "}", e.getValue());
        }
        return t;
    }

    private static String buildHelpText(String lang) {
        if ("en".equalsIgnoreCase(lang)) {
            return "Menu:\n- help / menu\n- pesan <produk> <jumlah>\n- bayar <orderId>\n- mulai (interactive)";
        }
        return "Menu:\n- help / menu\n- pesan <produk> <jumlah>\n- bayar <orderId>\n- mulai (opsi cepat)\n- cek 'jam buka', 'alamat', 'harga'\n- admins can send 'stats'\n";
    }

    private static void indexKeywords(String text) {
        String[] tokens = text.toLowerCase().split("\\W+");
        for (String t : tokens) {
            if (t.length() <= 2) continue;
            analyticsKeywordCount.merge(t, 1, Integer::sum);
        }
    }

    private static String buildAnalyticsReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("Analytics report:\nTotal users: ").append(sessions.size()).append("\nTop keywords:\n");
        analyticsKeywordCount.entrySet().stream()
                .sorted((a, b) -> b.getValue() - a.getValue())
                .limit(10)
                .forEach(e -> sb.append(" - ").append(e.getKey()).append(": ").append(e.getValue()).append("\n"));
        return sb.toString();
    }

    private static boolean isAdmin(String phone) {
        return admins.contains("admin:" + phone);
    }

    private static void handleAdminCommand(String adminPhone, String cmd) {
        // Example commands: addadmin 08..., removeadmin 08..., broadcast Hello
        String[] p = cmd.split("\\s+", 2);
        String op = p[0];
        String arg = p.length > 1 ? p[1] : "";
        switch (op) {
            case "addadmin":
                admins.add("admin:" + arg);
                sendAsync(adminPhone, "Admin added: " + arg);
                break;
            case "removeadmin":
                admins.remove("admin:" + arg);
                sendAsync(adminPhone, "Admin removed: " + arg);
                break;
            case "broadcast":
                // send to all users
                for (String u : sessions.keySet()) sendAsync(u, "[BROADCAST] " + arg);
                sendAsync(adminPhone, "Broadcast sent.");
                break;
            default:
                sendAsync(adminPhone, "Unknown admin command");
        }
    }

    private static void handleBroadcast(String adminPhone, String message) {
        if (!isAdmin(adminPhone)) {
            System.out.println("Unauthorized broadcast attempt by " + adminPhone);
            return;
        }
        System.out.println("Broadcasting message from admin " + adminPhone);
        for (String u : sessions.keySet()) sendAsync(u, "[Broadcast] " + message);
    }

    private static void notifyAdmins(String message) {
        for (String a : admins) {
            String phone = a.replace("admin:", "");
            sendAsync(phone, "[ADMIN NOTICE] " + message);
        }
    }

    private static void startReminderScheduler() {
        // 17. Example: daily reminder at 09:00 server time
        Runnable dailyTask = () -> {
            for (String phone : sessions.keySet()) {
                sendAsync(phone, "Pengingat harian: jangan lupa cek promo hari ini!");
            }
        };
        // schedule at fixed rate of 24h starting after 10 seconds (demo)
        scheduler.scheduleAtFixedRate(dailyTask, 10, 24 * 60 * 60, TimeUnit.SECONDS);
        System.out.println("Reminder scheduler started (demo every 24h, first after 10s).");
    }

    private static String generatePaymentLink(String orderId, String phone) {
        // 18. Simulate payment gateway integration by returning a fake link
        return "https://payments.example.com/pay?order=" + orderId + "&to=" + phone;
    }

    private static void sendMedia(String to, String filename, String mime) {
        // 19. Simulate sending media (in real use, you'd upload to WhatsApp media endpoint)
        sendAsync(to, "[MEDIA] Mengirim file " + filename + " (" + mime + ")");
    }

    private static void sendInteractive(String to, String text) {
        // 15. Simulate an interactive message with quick replies
        sendAsync(to, text + "\n(Ketik angka pilihan)");
    }

    // ------------------------------
    // Simple "AI / NLP" fallback (feature 14)
    // ------------------------------
    private static String simpleAiResponse(String text, UserSession u) {
        if (text == null || text.isBlank()) return null;
        String t = text.toLowerCase();
        // intent: greeting
        if (t.matches(".*\\b(h(i|alo)|selamat|hello)\\b.*")) return "Halo! Ada yang bisa saya bantu?";
        if (t.matches(".*\\b(terima kasih|makasih|thanks)\\b.*")) return "Sama-sama 😊";
        if (t.matches(".*\\b(cuaca|weather)\\b.*")) {
            // 12. External API example (simulated) - here we can integrate real API by modifying this method
            return "Cuaca hari ini: cerah, 30°C (simulasi).";
        }
        // fallback: canned AI
        String[] replies = {
                "Maaf, bisa jelaskan lagi?",
                "Hmm, saya coba cari informasinya... (simulasi)",
                "Saya belum paham, ketik 'help' untuk opsi."
        };
        // Use a small heuristic: if contains question mark, pick an explanatory reply
        if (t.contains("?")) return "Pertanyaan bagus — saya sedang mencari jawabannya (simulasi).";
        return replies[rand.nextInt(replies.length)];
    }

    // ------------------------------
    // WhatsApp Cloud API sender (feature 3 & used for real send)
    // ------------------------------
    private static void sendWhatsAppApi(String to, String text) {
        try {
            String url = WHATSAPP_API_BASE + PHONE_NUMBER_ID + "/messages";
            String body = "{"
                    + "\"messaging_product\":\"whatsapp\","
                    + "\"to\":\"" + to + "\","
                    + "\"type\":\"text\","
                    + "\"text\":{\"body\":\"" + escapeJson(text) + "\"}"
                    + "}";
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", "Bearer " + WHATSAPP_TOKEN)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            System.out.println("[API] sent to " + to + " -> status " + resp.statusCode() + " body: " + resp.body());
        } catch (Exception e) {
            System.err.println("Failed sendWhatsAppApi: " + e.getMessage());
        }
    }

    // ------------------------------
    // Utilities
    // ------------------------------
    private static Map<String, String> queryToMap(String query) {
        Map<String, String> result = new HashMap<>();
        if (query == null) return result;
        for (String param : query.split("&")) {
            String[] pair = param.split("=");
            if (pair.length > 1) result.put(pair[0], pair[1]);
            else result.put(pair[0], "");
        }
        return result;
    }

    private static String extractBetween(String s, String a, String b) {
        if (s == null || a == null || b == null) return null;
        int i = s.indexOf(a);
        if (i < 0) return null;
        int j = s.indexOf(b, i + a.length());
        if (j < 0) return null;
        return s.substring(i + a.length(), j);
    }

    private static boolean containsAny(String text, String...words) {
        for (String w : words) if (text.contains(w)) return true;
        return false;
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String simpleNameFromPhone(String phone) {
        return "User" + (phone.length() > 4 ? phone.substring(phone.length() - 4) : phone);
    }

    private static void shutdown() {
        System.out.println("Shutting down...");
        saveUserDb();
        scheduler.shutdown();
    }

    // ------------------------------
    // Small data classes
    // ------------------------------
    static class UserSession {
        String phone;
        String name;
        String lang;
        String role;
        LocalDateTime created = LocalDateTime.now();

        UserSession(String phone, String name, String lang, String role) {
            this.phone = phone;
            this.name = name == null ? simpleNameFromPhone(phone) : name;
            this.lang = lang == null ? "id" : lang;
            this.role = role == null ? "user" : role;
        }
    }
}
