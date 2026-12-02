package com.smtbot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.smtbot.api.WebhookHandler;
import com.smtbot.config.AppConfig;
import com.smtbot.ctrader.CTraderClient;
import com.smtbot.ctrader.CTraderTrader;
import com.smtbot.db.Database;
import com.smtbot.db.TradeRepository;
import com.smtbot.services.EmailSignalReader;
import com.smtbot.services.SignalService;
import com.smtbot.services.TelegramService;
import io.undertow.Handlers;
import io.undertow.Undertow;
import io.undertow.server.RoutingHandler;
import io.undertow.server.handlers.BlockingHandler;
import io.undertow.util.Headers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

/**
 * SMT + CISD bot.
 *
 *   java -jar smt-cisd-bot.jar [--conf conf.xml] [--test-telegram] [--encrypt-only]
 *
 * --encrypt-only   encrypt PLAIN values in conf.xml and exit
 * --test-telegram  send a test message through every bot / chat and exit
 */
public final class Main {

    private static final Logger LOG = LoggerFactory.getLogger(Main.class);

    public static void main(String[] args) throws Exception {
        String confPath = "conf.xml";
        boolean testTelegram = false;
        boolean testEmail = false;
        boolean encryptOnly = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--conf" -> confPath = args[++i];
                case "--test-telegram" -> testTelegram = true;
                case "--test-email" -> testEmail = true;
                case "--encrypt-only" -> encryptOnly = true;
                default -> {
                    System.err.println("Unknown argument: " + args[i]);
                    System.exit(2);
                }
            }
        }

        Path conf = Path.of(confPath).toAbsolutePath();
        if (!java.nio.file.Files.exists(conf)) {
            System.err.println(conf + " not found. Create it from the template:  cp conf.example.xml conf.xml"
                    + "  (or run scripts/setup_db.sh, which does it for you)");
            System.exit(2);
        }
        Path keyFile = conf.getParent().resolve("files_storage/keys/app.key");
        AppConfig cfg = AppConfig.load(conf.toString(), keyFile);
        if (encryptOnly) {
            System.out.println("conf.xml is encrypted. Key: " + keyFile);
            return;
        }

        TelegramService telegram = new TelegramService(cfg);
        if (testTelegram) {
            System.exit(runTelegramTest(telegram) ? 0 : 1);
        }
        if (testEmail) {
            System.exit(runEmailTest(cfg) ? 0 : 1);
        }

        Database db;
        try {
            db = new Database(cfg);
            db.migrate();
        } catch (Exception e) {
            LOG.error("Cannot start: PostgreSQL at {}:{} is not reachable or the schema failed: {}", cfg.dbHost, cfg.dbPort, e.toString());
            telegram.broadcastAll("⚠️ <b>SMT + CISD bot failed to start</b>: database unavailable. Check PostgreSQL and restart.");
            telegram.shutdown(15);
            throw e;
        }
        TradeRepository repo = new TradeRepository(db);

        CTraderClient ctrader = null;
        CTraderTrader trader = null;
        if (cfg.ctraderEnabled) {
            ctrader = new CTraderClient(cfg);
            trader = new CTraderTrader(cfg, ctrader);
        }
        SignalService service = new SignalService(cfg, repo, telegram, trader);
        if (ctrader != null) {
            ctrader.setListener(service);
            ctrader.start();
        }

        final java.util.List<EmailSignalReader> emailReaders = new java.util.ArrayList<>();
        if (cfg.emailEnabled) {
            for (AppConfig.Mailbox box : cfg.mailboxes) {
                EmailSignalReader r = new EmailSignalReader(box, cfg.emailPollSeconds, json -> service.handleEmail(box, json), telegram);
                r.start();
                emailReaders.add(r);
            }
        }

        final CTraderClient ct = ctrader;
        String base = cfg.restBasePath;
        RoutingHandler routes = Handlers.routing()
                .post(base + "/webhook/tradingview", new BlockingHandler(new WebhookHandler(cfg, service)))
                .get(base + "/health", exchange -> {
                    ObjectNode h = new ObjectMapper().createObjectNode();
                    h.put("status", "UP");
                    h.put("telegramBots", telegram.botCount());
                    h.put("execution", cfg.ctraderEnabled ? cfg.ctraderEnvironment : "OFF");
                    h.put("emailMailboxes", cfg.emailEnabled ? cfg.mailboxes.size() : 0);
                    if (ct != null) {
                        h.put("ctraderConnected", ct.isReady());
                    }
                    exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "application/json");
                    exchange.getResponseSender().send(h.toString());
                })
                .setFallbackHandler(exchange -> {
                    exchange.setStatusCode(404);
                    exchange.getResponseSender().send("{\"ok\":false,\"error\":\"not found\"}");
                });

        Undertow server = Undertow.builder()
                .addHttpListener(cfg.restPort, cfg.restHost)
                .setIoThreads(cfg.ioThreads)
                .setWorkerThreads(cfg.workerThreads)
                .setHandler(routes)
                .build();
        server.start();

        String url = "http://" + cfg.restHost + ":" + cfg.restPort + base;
        if (cfg.displayEndpoints) {
            LOG.info("POST {}/webhook/tradingview", url);
            LOG.info("GET  {}/health", url);
        }
        LOG.info("Started. Telegram bots: {}. Email mailboxes: {}. Execution: {}", telegram.botCount(),
                cfg.emailEnabled ? cfg.mailboxes.size() : 0, cfg.ctraderEnabled ? "cTrader " + cfg.ctraderEnvironment : "OFF (signals only)");
        telegram.broadcastAll("🚀 SMT + CISD bot started\nSignals from: "
                + (cfg.emailEnabled ? "TradingView email (" + TelegramService.esc(String.join(", ",
                        cfg.mailboxes.stream().map(AppConfig.Mailbox::name).toList())) + ") + webhook" : "webhook")
                + "\nExecution: "
                + (cfg.ctraderEnabled ? "cTrader " + cfg.ctraderEnvironment + " (" + cfg.riskPercent + "% risk)" : "OFF, signals only"));

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            LOG.info("Shutting down");
            server.stop();
            emailReaders.forEach(EmailSignalReader::stop);
            // Let an order in flight finish and be stored before cTrader and the pool go away.
            service.shutdown(30);
            if (ct != null) {
                ct.stop();
            }
            telegram.shutdown(10);
            db.close();
        }));
    }

    /** Logs in to the mailbox and counts unread TradingView emails, without reading or changing them. */
    private static boolean runEmailTest(AppConfig cfg) {
        if (!cfg.emailEnabled) {
            System.out.println("EMAIL_ALERTS is not enabled in conf.xml");
            return false;
        }
        boolean allOk = true;
        for (AppConfig.Mailbox box : cfg.mailboxes) {
            try {
                int n = EmailSignalReader.countUnread(box);
                System.out.printf("%-16s OK: %s, folder '%s' has %d unread email(s) from %s%s%n", box.name(), box.host(),
                        box.folder(), n, box.from(), box.secret() != null ? " (own secret)" : "");
            } catch (Exception e) {
                System.out.printf("%-16s FAILED: %s%n", box.name(), e.getMessage());
                allOk = false;
            }
        }
        return allOk;
    }

    private static boolean runTelegramTest(TelegramService telegram) {
        if (telegram.botCount() == 0) {
            System.out.println("No Telegram bots in conf.xml");
            return false;
        }
        boolean allOk = true;
        for (var bot : telegram.bots()) {
            for (String chat : bot.chatIds()) {
                boolean ok = telegram.send(bot, chat, "✅ Test from SMT + CISD bot\nBot: <b>" + TelegramService.esc(bot.name())
                        + "</b>\nModels: " + String.join(", ", bot.models()));
                System.out.printf("%-20s chat %-16s %s%n", bot.name(), chat, ok ? "OK" : "FAILED (see log)");
                allOk &= ok;
            }
        }
        return allOk;
    }
}
