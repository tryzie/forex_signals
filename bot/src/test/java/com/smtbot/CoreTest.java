package com.smtbot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.smtbot.config.AppConfig;
import com.smtbot.db.TradeRepository;
import com.smtbot.models.Signal;
import com.smtbot.services.RiskCalculator;
import com.smtbot.services.TelegramService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class CoreTest {

    @TempDir
    Path dir;

    @Test
    void confPlainValuesAreEncryptedAndReadBack() throws Exception {
        Path conf = dir.resolve("conf.xml");
        // Use the sample fixture, never the real conf.xml (setup_db.sh writes real credentials there).
        Files.copy(Path.of("src/test/resources/test-conf.xml"), conf);
        Path key = dir.resolve("files_storage/keys/app.key");

        AppConfig first = AppConfig.load(conf.toString(), key);
        String written = Files.readString(conf);
        assertFalse(written.contains("TYPE=\"PLAIN\">change-me"), "plain password must be gone");
        assertFalse(written.contains("REPLACE_WITH_BOTFATHER_TOKEN"), "token must be encrypted");
        assertTrue(written.contains("TYPE=\"ENCRYPTED\""));
        assertTrue(written.contains("<CLIENT_ID TYPE=\"PLAIN\"/>") || written.contains("<CLIENT_ID TYPE=\"PLAIN\"></CLIENT_ID>"),
                "empty PLAIN values stay PLAIN");
        assertTrue(Files.exists(key));

        AppConfig second = AppConfig.load(conf.toString(), key);
        assertEquals(written, Files.readString(conf), "second run must not rewrite the file");
        assertEquals("change-me", second.dbPassword);
        assertEquals(first.webhookSecret, second.webhookSecret);
        assertEquals("123456789:REPLACE_WITH_BOTFATHER_TOKEN", second.telegramBots.get(0).token());
        assertEquals(1, second.telegramBots.size(), "disabled bots are skipped");
        assertTrue(second.telegramBots.get(0).wants("WEEKLY"));
        assertEquals(1_200_000, second.pingAfterMs);
        assertEquals("/api/rest", second.restBasePath);
        assertFalse(second.telegramBots.get(0).toString().contains("REPLACE_WITH_BOTFATHER_TOKEN"), "toString hides token");
        try (var files = Files.list(dir)) {
            assertEquals(0, files.filter(f -> f.getFileName().toString().endsWith(".tmp")).count(), "no temp file left");
        }
    }

    @Test
    void multipleMailboxesAndTheOldSingleMailboxFormBothLoad() throws Exception {
        String base = Files.readString(Path.of("src/test/resources/test-conf.xml"));

        Path multi = dir.resolve("multi.xml");
        Files.writeString(multi, base.replace("<EMAIL_ALERTS ENABLED=\"NO\">", "<EMAIL_ALERTS ENABLED=\"YES\">")
                .replace("<MAILBOX NAME=\"Second person\" ENABLED=\"NO\">", "<MAILBOX NAME=\"Second person\" ENABLED=\"YES\">"));
        AppConfig m = AppConfig.load(multi.toString(), dir.resolve("k1/app.key"));
        assertEquals(2, m.mailboxes.size());
        assertEquals("Me", m.mailboxes.get(0).name());
        assertNull(m.mailboxes.get(0).secret(), "no SECRET -> uses the WEBHOOK SECRET");
        assertEquals("their-own-webhook-secret", m.mailboxes.get(1).secret());
        assertEquals("their@gmail.com", m.mailboxes.get(1).user());
        assertFalse(Files.readString(multi).contains("their-16-letter-app-password"), "mailbox passwords are encrypted");
        assertFalse(m.mailboxes.get(1).toString().contains("app-password"), "toString hides the password");

        Path one = dir.resolve("one.xml");
        String single = base.substring(0, base.indexOf("<EMAIL_ALERTS")) + """
                <EMAIL_ALERTS ENABLED="YES">
                    <HOST>imap.example.com</HOST>
                    <USERNAME TYPE="PLAIN">solo@example.com</USERNAME>
                    <PASSWORD TYPE="PLAIN">pw-123456</PASSWORD>
                    <FOLDER>TV</FOLDER>
                    <POLL SECONDS="30"/>
                  </EMAIL_ALERTS>
                """ + base.substring(base.indexOf("</EMAIL_ALERTS>") + "</EMAIL_ALERTS>".length());
        Files.writeString(one, single);
        AppConfig o = AppConfig.load(one.toString(), dir.resolve("k2/app.key"));
        assertEquals(1, o.mailboxes.size());
        assertEquals("imap.example.com", o.mailboxes.get(0).host());
        assertEquals(993, o.mailboxes.get(0).port());
        assertEquals("TV", o.mailboxes.get(0).folder());
        assertEquals(30, o.emailPollSeconds);
    }

    @Test
    void mailboxWithItsOwnSecretRejectsTheMainSecret() throws Exception {
        Path conf = dir.resolve("conf.xml");
        Files.copy(Path.of("src/test/resources/test-conf.xml"), conf);
        AppConfig cfg = AppConfig.load(conf.toString(), dir.resolve("k3/app.key"));
        var service = new com.smtbot.services.SignalService(cfg, null, null, null);
        var theirs = new AppConfig.Mailbox("Second person", "h", 993, "u", "p", "INBOX", "tradingview.com", "their-secret");
        String body = "{\"secret\":\"" + cfg.webhookSecret + "\",\"symbol\":\"EURUSD\"}";
        assertEquals(401, service.handleEmail(theirs, body).getStatusCode(), "main secret must not work for their mailbox");
    }

    @Test
    void confWithDoctypeIsRejected() throws Exception {
        Path conf = dir.resolve("xxe.xml");
        Files.writeString(conf, "<?xml version=\"1.0\"?><!DOCTYPE API [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>"
                + "<API><WEBHOOK><SECRET>&x;</SECRET></WEBHOOK></API>");
        assertThrows(Exception.class, () -> AppConfig.load(conf.toString(), dir.resolve("k/app.key")));
    }

    @Test
    void telegramTextIsSafe() {
        String token = "123:ABC";
        assertEquals("GET https://api.telegram.org/bot<token>/sendMessage",
                TelegramService.redact("GET https://api.telegram.org/bot123:ABC/sendMessage", token));
        String longHtml = "<b>x</b> &lt;y&gt; " + "a".repeat(5000);
        String plain = TelegramService.plainText(longHtml);
        assertTrue(plain.startsWith("x <y> "));
        assertTrue(plain.length() <= 4096);
        assertEquals("<b>a</b>", TelegramService.plainText("<b>&lt;b&gt;a&lt;/b&gt;</b>"));
    }

    @Test
    void htfTimeIsStoredAsUtc() {
        assertEquals("2023-11-14T22:13:20", TradeRepository.utc(1_700_000_000_000L).toString());
    }

    @Test
    void riskSizingRisksOnePercent() {
        // 10,000 USD, 1%, 20 pip stop -> 100 USD / 0.0020 = 50,000 units = 0.50 lots
        long v = RiskCalculator.volume(10_000, 1.0, 1.0, 0.0020, 100_000, 1_000_000_000L, 100_000);
        assertEquals(5_000_000, v);
        assertEquals(100.0, RiskCalculator.riskAmount(v, 0.0020, 1.0), 1e-9);

        // rounds DOWN to the step: 33.3 pip stop -> 0.30 lots
        assertEquals(3_000_000, RiskCalculator.volume(10_000, 1.0, 1.0, 0.00333, 100_000, 0, 100_000));

        // 1.0851 - 1.0831 is 0.0019999999 in floating point; must still be 0.50 lots
        assertEquals(5_000_000, RiskCalculator.volume(10_000, 1.0, 1.0,
                RiskCalculator.roundPrice(1.0851 - 1.0831, 5), 100_000, 0, 100_000));

        // too small for 0.01 lot -> 0 (skip, never over-risk)
        assertEquals(0, RiskCalculator.volume(50, 1.0, 1.0, 0.0100, 100_000, 0, 100_000));
    }

    @Test
    void relativeDistancesUseCTraderUnits() {
        assertEquals(200, RiskCalculator.relative(0.0020, 5));
        assertEquals(1230, RiskCalculator.relative(0.01234, 4)); // 4-digit symbol aligned to 10
        assertEquals(1.08765, RiskCalculator.roundPrice(1.087654, 5));
    }

    @Test
    void signalParsingValidatesLevels() throws Exception {
        ObjectMapper m = new ObjectMapper();
        String ok = """
                {"symbol":"EURUSD","side":"SELL","model":"Weekly","entry_tf":"4H","entry":1.0850,
                 "sl":1.0900,"tp":1.0700,"rr":3.0,"lots":0.2,"htf_time":1700000000000,"bar_time":1700000000000,"sent_at":1}""";
        Signal s = Signal.parse(m.readTree(ok), ok);
        assertEquals(Signal.Side.SELL, s.side());
        assertEquals("WEEKLY", s.model());
        assertEquals("EURUSD|WEEKLY|SELL|1700000000000", s.signalKey());
        assertEquals("", s.smt());

        String withSmt = ok.replace("\"entry_tf\":\"4H\",", "\"entry_tf\":\"4H\",\"smt\":\"USDX took prev Weekly low, EURUSD failed to take the high\",");
        assertEquals("USDX took prev Weekly low, EURUSD failed to take the high", Signal.parse(m.readTree(withSmt), withSmt).smt());

        String bad = ok.replace("\"sl\":1.0900", "\"sl\":1.0800");
        assertThrows(IllegalArgumentException.class, () -> Signal.parse(m.readTree(bad), bad));
        String noSide = ok.replace("\"side\":\"SELL\",", "");
        assertThrows(IllegalArgumentException.class, () -> Signal.parse(m.readTree(noSide), noSide));
        String longSymbol = ok.replace("\"EURUSD\"", "\"" + "X".repeat(21) + "\"");
        assertThrows(IllegalArgumentException.class, () -> Signal.parse(m.readTree(longSymbol), longSymbol));
    }
}
