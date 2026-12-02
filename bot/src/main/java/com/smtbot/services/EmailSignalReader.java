package com.smtbot.services;

import com.smtbot.config.AppConfig;
import com.smtbot.utils.TransactionWrapper;
import jakarta.mail.BodyPart;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.search.FlagTerm;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * For the free TradingView plan (no webhooks): TradingView emails each alert, with the
 * indicator's JSON message in the body. This reads unread emails from TradingView over IMAP,
 * passes the JSON to SignalService#handleEmail and marks them read.
 */
public final class EmailSignalReader {

    private static final Logger LOG = LoggerFactory.getLogger(EmailSignalReader.class);
    /** The indicator's alert JSON is flat (no nested objects) and always has "secret". */
    private static final Pattern SIGNAL_JSON = Pattern.compile("\\{[^{}]*\"secret\"[^{}]*\\}", Pattern.DOTALL);
    private static final int ALERT_AFTER_FAILURES = 3;

    private final AppConfig.Mailbox box;
    private final int pollSeconds;
    private final Function<String, TransactionWrapper<String>> onSignal;
    private final TelegramService telegram;
    private final ScheduledExecutorService scheduler;
    private int failures;

    /** @param onSignal normally {@code json -> signalService.handleEmail(box, json)} */
    public EmailSignalReader(AppConfig.Mailbox box, int pollSeconds,
                             Function<String, TransactionWrapper<String>> onSignal, TelegramService telegram) {
        this.box = box;
        this.pollSeconds = pollSeconds;
        this.onSignal = onSignal;
        this.telegram = telegram;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "email-" + box.name());
            t.setDaemon(true);
            return t;
        });
    }

    public void start() {
        LOG.info("Email alerts [{}]: checking {} folder '{}' every {}s for mail from {}",
                box.name(), box.host(), box.folder(), pollSeconds, box.from());
        scheduler.scheduleWithFixedDelay(this::pollSafely, 2, pollSeconds, TimeUnit.SECONDS);
    }

    public void stop() {
        scheduler.shutdownNow();
    }

    private void pollSafely() {
        try {
            int n = poll();
            if (failures >= ALERT_AFTER_FAILURES) {
                telegram.broadcastAll("🟢 Email alerts: mailbox '" + TelegramService.esc(box.name()) + "' reachable again");
            }
            failures = 0;
            if (n > 0) {
                LOG.info("Email alerts [{}]: processed {} TradingView email(s)", box.name(), n);
            }
        } catch (Exception e) {
            failures++;
            LOG.warn("Email alerts [{}]: mailbox check failed ({}x): {}", box.name(), failures, e.toString());
            if (failures == ALERT_AFTER_FAILURES) {
                telegram.broadcastAll("🔴 Email alerts: cannot read mailbox '" + TelegramService.esc(box.name()) + "' (" + TelegramService.esc(e.getMessage())
                        + "). TradingView signals are not arriving. Check EMAIL_ALERTS in conf.xml.");
            }
        }
    }

    /** One mailbox check. Returns the number of TradingView emails handled. Also used by --test-email. */
    public int poll() throws Exception {
        try (Store store = openStore(box)) {
            Folder folder = store.getFolder(box.folder());
            if (!folder.exists()) {
                throw new IllegalStateException(missingFolder(store, box.folder()));
            }
            folder.open(Folder.READ_WRITE);
            try {
                java.util.List<Message> unread = unreadFromSender(folder, box.from());
                for (Message m : unread) {
                    handle(m);
                }
                return unread.size();
            } finally {
                folder.close(false);
            }
        }
    }

    /** Read-only check for --test-email: logs in and counts unread TradingView emails. */
    public static int countUnread(AppConfig.Mailbox box) throws Exception {
        try (Store store = openStore(box)) {
            Folder folder = store.getFolder(box.folder());
            if (!folder.exists()) {
                throw new IllegalStateException(missingFolder(store, box.folder()));
            }
            folder.open(Folder.READ_ONLY);
            try {
                return unreadFromSender(folder, box.from()).size();
            } finally {
                folder.close(false);
            }
        }
    }

    /** "folder/label 'X' does not exist. Folders the bot can see: INBOX, [Gmail]/All Mail, ..." */
    private static String missingFolder(Store store, String wanted) {
        StringBuilder sb = new StringBuilder("folder/label '" + wanted + "' does not exist. Folders the bot can see: ");
        try {
            java.util.List<String> names = new java.util.ArrayList<>();
            for (Folder f : store.getDefaultFolder().list("*")) {
                if ((f.getType() & Folder.HOLDS_MESSAGES) != 0) {
                    names.add(f.getFullName());
                }
            }
            sb.append(names.isEmpty() ? "(none)" : String.join(", ", names));
        } catch (Exception e) {
            sb.append("(could not list: ").append(e.getMessage()).append(')');
        }
        return sb.toString();
    }

    /**
     * Unread messages whose From address contains {@code from}. The server filters on unread;
     * the sender is checked here because IMAP FROM search is substring-based on some servers
     * (Gmail) and exact on others.
     */
    private static java.util.List<Message> unreadFromSender(Folder folder, String from) throws Exception {
        String needle = from.toLowerCase(java.util.Locale.ROOT);
        java.util.List<Message> out = new java.util.ArrayList<>();
        for (Message m : folder.search(new FlagTerm(new Flags(Flags.Flag.SEEN), false))) {
            jakarta.mail.Address[] senders = m.getFrom();
            if (senders == null) {
                continue;
            }
            for (jakarta.mail.Address a : senders) {
                String addr = a instanceof jakarta.mail.internet.InternetAddress ia ? ia.getAddress() : a.toString();
                if (addr != null && addr.toLowerCase(java.util.Locale.ROOT).contains(needle)) {
                    out.add(m);
                    break;
                }
            }
        }
        return out;
    }

    private void handle(Message m) throws Exception {
        String subject = m.getSubject();
        String json = findSignalJson(extractText(m));
        m.setFlag(Flags.Flag.SEEN, true);
        if (json == null) {
            LOG.info("Email alerts [{}]: '{}' has no signal JSON (set the indicator's alert format to JSON); skipped", box.name(), subject);
            return;
        }
        TransactionWrapper<String> r = onSignal.apply(json);
        if (r.hasErrors()) {
            LOG.warn("Email alerts [{}]: '{}' rejected: {}", box.name(), subject, r.getErrors());
        } else {
            LOG.info("Email alerts [{}]: '{}' -> {}", box.name(), subject, r.getData());
        }
    }

    private static Store openStore(AppConfig.Mailbox box) throws Exception {
        Properties props = new Properties();
        props.put("mail.store.protocol", "imaps");
        props.put("mail.imaps.connectiontimeout", "15000");
        props.put("mail.imaps.timeout", "30000");
        props.put("mail.imaps.ssl.checkserveridentity", "true");
        // Any -Dmail.* JVM option overrides the defaults above (e.g. a mail server with its own certificate).
        System.getProperties().stringPropertyNames().stream()
                .filter(k -> k.startsWith("mail."))
                .forEach(k -> props.put(k, System.getProperty(k)));
        Session session = Session.getInstance(props);
        Store store = session.getStore("imaps");
        store.connect(box.host(), box.port(), box.user(), box.password());
        return store;
    }

    // ------------------------------------------------------------------ parsing

    /** Plain-text parts are preferred; HTML is stripped to text if that is all there is. */
    static String extractText(Part p) throws Exception {
        StringBuilder plain = new StringBuilder();
        StringBuilder html = new StringBuilder();
        collect(p, plain, html);
        return plain.length() > 0 ? plain.toString() : htmlToText(html.toString());
    }

    private static void collect(Part p, StringBuilder plain, StringBuilder html) throws Exception {
        if (p.isMimeType("text/plain")) {
            plain.append(p.getContent()).append('\n');
        } else if (p.isMimeType("text/html")) {
            html.append(p.getContent()).append('\n');
        } else if (p.isMimeType("multipart/*")) {
            Multipart mp = (Multipart) p.getContent();
            for (int i = 0; i < mp.getCount(); i++) {
                BodyPart bp = mp.getBodyPart(i);
                collect(bp, plain, html);
            }
        }
    }

    static String htmlToText(String html) {
        String text = html.replaceAll("(?is)<(script|style)[^>]*>.*?</\\1>", " ")
                .replaceAll("(?i)<br\\s*/?>", "\n")
                .replaceAll("<[^>]+>", " ");
        return text.replace("&quot;", "\"").replace("&#34;", "\"").replace("&#x22;", "\"")
                .replace("&#39;", "'").replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&nbsp;", " ").replace("&amp;", "&");
    }

    /** The first {...} object containing "secret", with any line wrapping removed. Null if none. */
    static String findSignalJson(String text) {
        if (text == null) {
            return null;
        }
        Matcher m = SIGNAL_JSON.matcher(text);
        return m.find() ? m.group().replaceAll("[\\r\\n]+", "") : null;
    }
}
