package com.smtbot.services;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.smtbot.config.AppConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Sends messages through every Telegram bot in conf.xml (each created with BotFather).
 * A bot only receives the models listed in its MODELS attribute ("ALL" = everything).
 * Sending is asynchronous so a slow Telegram never delays the webhook response.
 */
public final class TelegramService {

    private static final Logger LOG = LoggerFactory.getLogger(TelegramService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** Telegram's limit for one message. */
    static final int MAX_TEXT = 4096;

    private final String apiBase;
    private final List<AppConfig.TelegramBot> bots;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ExecutorService sender = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "telegram-sender");
        t.setDaemon(true);
        return t;
    });

    public TelegramService(AppConfig cfg) {
        this.apiBase = cfg.telegramApiBase;
        this.bots = cfg.telegramBots;
    }

    public int botCount() {
        return bots.size();
    }

    /** Sends to the bots subscribed to this model. */
    public void broadcast(String model, String html) {
        for (AppConfig.TelegramBot bot : bots) {
            if (bot.wants(model)) {
                sendAsync(bot, html);
            }
        }
    }

    /** Sends to every bot (startup, connection problems). */
    public void broadcastAll(String html) {
        for (AppConfig.TelegramBot bot : bots) {
            sendAsync(bot, html);
        }
    }

    private void sendAsync(AppConfig.TelegramBot bot, String html) {
        for (String chatId : bot.chatIds()) {
            sender.submit(() -> send(bot, chatId, html));
        }
    }

    /** Blocking send with one retry on HTTP 429. Returns true on success. Used directly by --test-telegram. */
    public boolean send(AppConfig.TelegramBot bot, String chatId, String html) {
        ObjectNode body = JSON.createObjectNode();
        body.put("chat_id", chatId);
        if (html.length() <= MAX_TEXT) {
            body.put("text", html);
            body.put("parse_mode", "HTML");
        } else {
            // Cutting HTML can break a tag and Telegram would reject it: send as plain text instead.
            body.put("text", plainText(html));
        }
        body.put("disable_web_page_preview", true);
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(apiBase + "/bot" + bot.token() + "/sendMessage"))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                        .build();
                HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() == 200) {
                    return true;
                }
                JsonNode err = parse(res.body());
                if (res.statusCode() == 429 && attempt == 1) {
                    long wait = err.path("parameters").path("retry_after").asLong(3);
                    Thread.sleep(Math.min(wait, 30) * 1000);
                    continue;
                }
                LOG.warn("Telegram bot '{}' chat {} failed: HTTP {} {}", bot.name(), chatId, res.statusCode(),
                        redact(err.path("description").asText(res.body()), bot.token()));
                return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (Exception e) {
                // The token is part of the URL: never let it reach the log through an exception message.
                LOG.warn("Telegram bot '{}' chat {} failed: {}", bot.name(), chatId, redact(e.toString(), bot.token()));
                if (attempt == 2) {
                    return false;
                }
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    /** Lets queued messages go out before exit (called from the shutdown hook). */
    public void shutdown(long waitSeconds) {
        sender.shutdown();
        try {
            if (!sender.awaitTermination(waitSeconds, TimeUnit.SECONDS)) {
                sender.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public List<AppConfig.TelegramBot> bots() {
        return bots;
    }

    private static JsonNode parse(String s) {
        try {
            return JSON.readTree(s);
        } catch (Exception e) {
            return JSON.createObjectNode();
        }
    }

    public static String redact(String s, String token) {
        return s == null || token == null || token.isEmpty() ? s : s.replace(token, "<token>");
    }

    /** Tags removed, entities decoded, cut to Telegram's limit. */
    public static String plainText(String html) {
        String t = html.replaceAll("<[^>]*>", "").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&amp;", "&");
        if (t.length() <= MAX_TEXT) {
            return t;
        }
        int end = MAX_TEXT - 1;
        if (Character.isHighSurrogate(t.charAt(end - 1))) {
            end--;
        }
        return t.substring(0, end) + "…";
    }

    public static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
