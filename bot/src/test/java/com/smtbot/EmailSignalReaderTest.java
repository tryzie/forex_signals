package com.smtbot;

import com.icegreen.greenmail.junit5.GreenMailExtension;
import com.icegreen.greenmail.util.GreenMailUtil;
import com.icegreen.greenmail.util.ServerSetup;
import com.icegreen.greenmail.util.ServerSetupTest;
import com.smtbot.config.AppConfig;
import com.smtbot.services.EmailSignalReader;
import com.smtbot.utils.TransactionWrapper;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class EmailSignalReaderTest {

    @RegisterExtension
    static GreenMailExtension mail = new GreenMailExtension(new ServerSetup[]{ServerSetupTest.SMTP, ServerSetupTest.IMAPS});

    private static final String JSON = "{\"secret\":\"s3cret\",\"symbol\":\"EURUSD\",\"side\":\"SELL\",\"model\":\"Monthly\","
            + "\"entry_tf\":\"Daily\",\"smt\":\"USDX took prev Monthly low, EURUSD failed to take the high\","
            + "\"entry\":1.1725,\"sl\":1.1810,\"tp\":1.15042,\"rr\":2.6,\"lots\":0.12,\"htf_time\":1,\"bar_time\":1,\"sent_at\":1}";

    @Test
    void findsJsonInPlainAndHtmlBodies() throws Exception {
        assertEquals(JSON, find("Your SMT-CISD alert was triggered:\n" + JSON + "\n\nView chart"));
        String html = "<html><body><p>Alert</p><div>" + JSON.replace("\"", "&quot;") + "</div></body></html>";
        assertEquals(JSON, find(html(html)));
        assertNull(find("SMT + CISD SELL on EURUSD at 1.17"));
    }

    @Test
    void readsUnreadTradingViewMailOnlyAndMarksItRead() throws Exception {
        mail.setUser("me@example.com", "me@example.com", "app-pass");
        deliver("noreply@tradingview.com", "Alert: SMT-CISD", "Alert fired\n" + JSON);
        deliver("friend@example.com", "Lunch?", "not a signal " + JSON);
        assertTrue(mail.waitForIncomingEmail(5000, 2), "test emails delivered");

        AppConfig.Mailbox box = new AppConfig.Mailbox("me", "127.0.0.1", ServerSetupTest.IMAPS.getPort(),
                "me@example.com", "app-pass", "INBOX", "tradingview.com", null);
        System.setProperty("mail.imaps.ssl.trust", "*");          // GreenMail uses a self-signed certificate
        System.setProperty("mail.imaps.ssl.checkserveridentity", "false");

        List<String> received = new ArrayList<>();
        assertEquals(1, EmailSignalReader.countUnread(box));
        EmailSignalReader reader = new EmailSignalReader(box, 20, body -> {
            received.add(body);
            return new TransactionWrapper<>("accepted");
        }, null);
        assertEquals(1, reader.poll());
        assertEquals(List.of(JSON), received);
        assertEquals(0, reader.poll(), "a handled email is marked read and not processed twice");
        assertEquals(1, unreadFrom("friend@example.com", box), "other mail is left untouched");

        AppConfig.Mailbox wrongFolder = new AppConfig.Mailbox("me", box.host(), box.port(), box.user(), box.password(),
                "TradingView", box.from(), null);
        Exception e = assertThrows(Exception.class, () -> EmailSignalReader.countUnread(wrongFolder));
        assertTrue(e.getMessage().contains("Folders the bot can see: INBOX"), e.getMessage());
    }

    private static void deliver(String from, String subject, String body) throws Exception {
        MimeMessage m = new MimeMessage(GreenMailUtil.getSession(ServerSetupTest.SMTP));
        m.setFrom(new InternetAddress(from));
        m.setRecipient(Message.RecipientType.TO, new InternetAddress("me@example.com"));
        m.setSubject(subject);
        m.setText(body);
        GreenMailUtil.sendMimeMessage(m);
    }

    private static int unreadFrom(String from, AppConfig.Mailbox box) throws Exception {
        Properties p = new Properties();
        p.put("mail.imaps.ssl.trust", "*");
        p.put("mail.imaps.ssl.checkserveridentity", "false");
        try (Store s = Session.getInstance(p).getStore("imaps")) {
            s.connect(box.host(), box.port(), box.user(), box.password());
            Folder f = s.getFolder("INBOX");
            f.open(Folder.READ_ONLY);
            int n = 0;
            for (Message m : f.getMessages()) {
                if (!m.isSet(Flags.Flag.SEEN) && m.getFrom()[0].toString().contains(from)) {
                    n++;
                }
            }
            f.close(false);
            return n;
        }
    }

    private static String find(String text) throws Exception {
        Method m = EmailSignalReader.class.getDeclaredMethod("findSignalJson", String.class);
        m.setAccessible(true);
        return (String) m.invoke(null, text);
    }

    private static String html(String html) throws Exception {
        Method m = EmailSignalReader.class.getDeclaredMethod("htmlToText", String.class);
        m.setAccessible(true);
        return (String) m.invoke(null, html);
    }
}
