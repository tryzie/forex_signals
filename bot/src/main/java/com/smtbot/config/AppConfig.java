package com.smtbot.config;

import org.w3c.dom.Document;
import org.w3c.dom.Element;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** Typed view of conf.xml. Load once at startup with {@link #load(String, Path)}. */
public final class AppConfig {

    /** One Telegram bot created with BotFather, the chats it posts to and the models it receives. */
    public record TelegramBot(String name, String token, List<String> chatIds, Set<String> models) {
        public boolean wants(String model) {
            return models.contains("ALL") || models.contains(model.toUpperCase(Locale.ROOT));
        }

        /** Never print the BotFather token. */
        @Override
        public String toString() {
            return "TelegramBot[name=" + name + ", chatIds=" + chatIds + ", models=" + models + "]";
        }
    }

    // Undertow
    public boolean displayEndpoints;
    public int ioThreads;
    public int workerThreads;
    public int restPort;
    public String restHost;
    public String restBasePath;

    // DB
    public String dbHost;
    public int dbPort;
    public String dbName;
    public String dbUser;
    public String dbPassword;
    public boolean showSql;
    public int poolInitial;
    public int poolMax;
    public long findFreeConnMs;
    public long downsizeAfterMs;
    public long pingAfterMs;

    // Webhook
    public String webhookSecret;
    public long maxSignalAgeSeconds;
    public boolean ipFilterEnabled;
    public boolean trustProxyHeader;
    public Set<String> allowedIps = Set.of();

    /**
     * One mailbox that receives TradingView alert emails (one per TradingView account).
     * {@code secret} is the webhook secret that account's indicator uses; null means the WEBHOOK SECRET.
     */
    public record Mailbox(String name, String host, int port, String user, String password,
                          String folder, String from, String secret) {
        @Override
        public String toString() {
            return "Mailbox[" + name + " " + user + "@" + host + " folder=" + folder + "]";
        }
    }

    // Email alerts (free TradingView plan: alerts arrive by email, read over IMAP)
    public boolean emailEnabled;
    public List<Mailbox> mailboxes = new ArrayList<>();
    public int emailPollSeconds;
    public long emailMaxSignalAgeSeconds;

    // Telegram
    public String telegramApiBase;
    public List<TelegramBot> telegramBots = new ArrayList<>();

    // cTrader
    public boolean ctraderEnabled;
    public String ctraderEnvironment;
    public String ctraderHostOverride;
    public String ctraderClientId;
    public String ctraderClientSecret;
    public volatile String ctraderAccessToken;
    public volatile String ctraderRefreshToken;
    public String confPath;
    public long ctraderAccountId;
    public String ctraderSymbol;
    public String ctraderLabel;

    // Risk
    public double riskPercent;
    public int maxOpenTrades;
    public double accountCcyPerUsd;
    public Set<String> allowedModels = Set.of();
    public double maxEntryDriftPips;

    public static AppConfig load(String confPath, Path keyFile) throws Exception {
        AESUtils.init(keyFile);
        Document doc = ConfXMLHandler.processAndEncrypt(confPath);
        AppConfig c = new AppConfig();
        c.confPath = confPath;

        c.displayEndpoints = yes(val(doc, "/API/UNDERTOW/@DISPLAY_ENDPOINTS", "YES"));
        c.ioThreads = intVal(doc, "/API/UNDERTOW/@IO_THREAD_POOL", 4);
        c.workerThreads = intVal(doc, "/API/UNDERTOW/@WORKER_THREAD_POOL", 16);
        c.restPort = intVal(doc, "/API/UNDERTOW/PORT/@REST", 9010);
        c.restHost = val(doc, "/API/UNDERTOW/HOST/@REST", "0.0.0.0");
        c.restBasePath = trimSlash(val(doc, "/API/UNDERTOW/BASE_PATH/@REST", "/api/rest"));

        c.dbHost = val(doc, "/API/DB/HOST", "localhost");
        c.dbPort = intVal(doc, "/API/DB/PORT", 5432);
        c.dbName = required(doc, "/API/DB/DATABASE_NAME");
        c.dbUser = required(doc, "/API/DB/USERNAME");
        c.dbPassword = val(doc, "/API/DB/PASSWORD", "");
        c.showSql = Boolean.parseBoolean(val(doc, "/API/DB/SHOW_SQL", "false"));
        c.poolInitial = intVal(doc, "/API/DB/SLING_RING/INITIAL_POOL_SIZE/@VALUE", 2);
        c.poolMax = intVal(doc, "/API/DB/SLING_RING/MAXIMUM_POOL_SIZE/@VALUE", 10);
        c.findFreeConnMs = millis(doc, "/API/DB/SLING_RING/FIND_FREE_CONN_AFTER", 1500);
        c.downsizeAfterMs = millis(doc, "/API/DB/SLING_RING/DOWNSIZE_AFTER", 120_000);
        c.pingAfterMs = millis(doc, "/API/DB/SLING_RING/PING_AFTER", 3_600_000);

        c.webhookSecret = required(doc, "/API/WEBHOOK/SECRET");
        c.maxSignalAgeSeconds = intVal(doc, "/API/WEBHOOK/MAX_SIGNAL_AGE/@SECONDS", 180);
        c.ipFilterEnabled = yes(val(doc, "/API/WEBHOOK/ALLOWED_IPS/@ENABLED", "NO"));
        c.trustProxyHeader = yes(val(doc, "/API/WEBHOOK/ALLOWED_IPS/@TRUST_PROXY_HEADER", "NO"));
        c.allowedIps = csv(val(doc, "/API/WEBHOOK/ALLOWED_IPS", ""), false);

        c.emailEnabled = yes(val(doc, "/API/EMAIL_ALERTS/@ENABLED", "NO"));
        c.emailPollSeconds = Math.max(10, intVal(doc, "/API/EMAIL_ALERTS/POLL/@SECONDS", 20));
        c.emailMaxSignalAgeSeconds = intVal(doc, "/API/EMAIL_ALERTS/MAX_SIGNAL_AGE/@SECONDS", 600);
        if (c.emailEnabled) {
            List<Element> boxes = ConfXMLHandler.readElements(doc, "/API/EMAIL_ALERTS/MAILBOX");
            if (boxes.isEmpty()) {
                // Single-mailbox form: HOST, USERNAME, ... directly under EMAIL_ALERTS.
                c.mailboxes.add(mailbox(ConfXMLHandler.readElements(doc, "/API/EMAIL_ALERTS").get(0), "default"));
            } else {
                for (Element box : boxes) {
                    if (yes(attr(box, "ENABLED", "YES"))) {
                        c.mailboxes.add(mailbox(box, attr(box, "NAME", "mailbox " + (c.mailboxes.size() + 1))));
                    }
                }
            }
            if (c.mailboxes.isEmpty()) {
                throw new IllegalArgumentException("EMAIL_ALERTS is enabled but has no enabled MAILBOX");
            }
        }

        c.telegramApiBase = trimSlash(val(doc, "/API/TELEGRAM/@API_BASE", "https://api.telegram.org"));
        for (Element bot : ConfXMLHandler.readElements(doc, "/API/TELEGRAM/BOT")) {
            if (!yes(attr(bot, "ENABLED", "YES"))) {
                continue;
            }
            String name = attr(bot, "NAME", "bot");
            String token = ConfXMLHandler.readValue(bot, "TOKEN");
            List<String> chats = new ArrayList<>(csv(ConfXMLHandler.readValue(bot, "CHAT_IDS"), false));
            if (token == null || token.isBlank() || chats.isEmpty()) {
                throw new IllegalArgumentException("Telegram bot '" + name + "' needs a TOKEN and at least one CHAT_IDS entry");
            }
            c.telegramBots.add(new TelegramBot(name, token, chats, csv(attr(bot, "MODELS", "ALL"), true)));
        }

        c.ctraderEnabled = yes(val(doc, "/API/CTRADER/@ENABLED", "NO"));
        c.ctraderEnvironment = val(doc, "/API/CTRADER/@ENVIRONMENT", "DEMO").toUpperCase(Locale.ROOT);
        c.ctraderHostOverride = val(doc, "/API/CTRADER/@HOST_OVERRIDE", "");
        c.ctraderSymbol = val(doc, "/API/CTRADER/SYMBOL", "EURUSD");
        c.ctraderLabel = val(doc, "/API/CTRADER/LABEL", "SMT-CISD");
        if (c.ctraderEnabled) {
            c.ctraderClientId = required(doc, "/API/CTRADER/CLIENT_ID");
            c.ctraderClientSecret = required(doc, "/API/CTRADER/CLIENT_SECRET");
            c.ctraderAccessToken = required(doc, "/API/CTRADER/ACCESS_TOKEN");
            c.ctraderRefreshToken = val(doc, "/API/CTRADER/REFRESH_TOKEN", "");
            c.ctraderAccountId = Long.parseLong(required(doc, "/API/CTRADER/ACCOUNT_ID"));
            if (!c.ctraderEnvironment.equals("DEMO") && !c.ctraderEnvironment.equals("LIVE")) {
                throw new IllegalArgumentException("CTRADER ENVIRONMENT must be DEMO or LIVE");
            }
        }

        c.riskPercent = Double.parseDouble(val(doc, "/API/RISK/RISK_PERCENT", "1.0"));
        c.maxOpenTrades = intVal(doc, "/API/RISK/MAX_OPEN_TRADES", 3);
        c.accountCcyPerUsd = Double.parseDouble(val(doc, "/API/RISK/ACCOUNT_CCY_PER_USD", "1.0"));
        c.allowedModels = csv(val(doc, "/API/RISK/EXECUTE_MODELS", "MONTHLY,WEEKLY,DAILY,4H"), true);
        c.maxEntryDriftPips = Double.parseDouble(val(doc, "/API/RISK/MAX_ENTRY_DRIFT_PIPS", "5"));
        if (c.riskPercent <= 0 || c.riskPercent > 5) {
            throw new IllegalArgumentException("RISK_PERCENT must be between 0 and 5");
        }
        return c;
    }

    public String jdbcUrl() {
        return "jdbc:postgresql://" + dbHost + ":" + dbPort + "/" + dbName;
    }

    // ---------------------------------------------------------------- helpers

    private static Mailbox mailbox(Element e, String name) throws Exception {
        String user = ConfXMLHandler.readValue(e, "USERNAME");
        String password = ConfXMLHandler.readValue(e, "PASSWORD");
        if (user == null || user.isBlank() || password == null || password.isBlank()) {
            throw new IllegalArgumentException("Email mailbox '" + name + "' needs USERNAME and PASSWORD");
        }
        String secret = ConfXMLHandler.readValue(e, "SECRET");
        return new Mailbox(name,
                elemVal(e, "HOST", "imap.gmail.com"),
                Integer.parseInt(elemVal(e, "PORT", "993")),
                user.trim(), password.trim(),
                elemVal(e, "FOLDER", "INBOX"),
                elemVal(e, "FROM", "tradingview.com"),
                secret == null || secret.isBlank() ? null : secret.trim());
    }

    private static String elemVal(Element e, String child, String def) throws Exception {
        String v = ConfXMLHandler.readValue(e, child);
        return v == null || v.isBlank() ? def : v.trim();
    }

    private static String val(Document doc, String xpath, String def) throws Exception {
        String v = ConfXMLHandler.readValue(doc, xpath);
        return v == null || v.isBlank() ? def : v.trim();
    }

    private static String required(Document doc, String xpath) throws Exception {
        String v = ConfXMLHandler.readValue(doc, xpath);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("conf.xml: " + xpath + " is required");
        }
        return v.trim();
    }

    private static int intVal(Document doc, String xpath, int def) throws Exception {
        return Integer.parseInt(val(doc, xpath, String.valueOf(def)));
    }

    /** Reads <X TIME_UNIT="MINUTES" VALUE="2"/> as milliseconds. */
    private static long millis(Document doc, String xpath, long def) throws Exception {
        String value = ConfXMLHandler.readValue(doc, xpath + "/@VALUE");
        if (value == null || value.isBlank()) {
            return def;
        }
        String unit = val(doc, xpath + "/@TIME_UNIT", "MILLISECONDS");
        return java.util.concurrent.TimeUnit.valueOf(unit.toUpperCase(Locale.ROOT)).toMillis(Long.parseLong(value.trim()));
    }

    private static String attr(Element e, String name, String def) {
        String v = e.getAttribute(name);
        return v == null || v.isBlank() ? def : v.trim();
    }

    private static boolean yes(String v) {
        return "YES".equalsIgnoreCase(v) || "TRUE".equalsIgnoreCase(v);
    }

    private static Set<String> csv(String v, boolean upper) {
        if (v == null || v.isBlank()) {
            return new LinkedHashSet<>();
        }
        return Arrays.stream(v.split("[,\\s]+"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> upper ? s.toUpperCase(Locale.ROOT) : s)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private static String trimSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
