package ru.zgys.personalassistant.mail;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.regex.Pattern;

import jakarta.mail.FetchProfile;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.UIDFolder;
import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeUtility;
import jakarta.mail.search.AndTerm;
import jakarta.mail.search.ReceivedDateTerm;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPMessage;
import org.jsoup.Jsoup;

final class ImapInbox implements Inbox {
    private static final int FETCH_BATCH = 100;
    private static final int PREVIEW_BYTES = 16 * 1024;
    private static final Pattern WHITESPACE = Pattern.compile("[\\s\\p{Cntrl}]+", Pattern.UNICODE_CHARACTER_CLASS);
    private final Session session;
    private final String host;
    private final int port;
    private final String account;
    private final String password;

    ImapInbox(Session session, String host, int port, String account, String password) {
        this.session = session;
        this.host = host;
        this.port = port;
        this.account = account;
        this.password = password;
    }

    @Override
    public Selection read(Instant start, Instant end) {
        try (var store = session.getStore("imap")) {
            store.connect(host, port, account, password);
            IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX");
            inbox.open(Folder.READ_ONLY);
            try {
                long uidValidity = inbox.getUIDValidity();
                if (uidValidity <= 0 || inbox.getUIDNotSticky()) {
                    throw new Unavailable();
                }
                return new Selection(account, uidValidity, messages(inbox, start, end));
            } finally {
                inbox.close(false);
            }
        } catch (MessagingException | IOException ex) {
            throw new Unavailable();
        }
    }

    private static List<Mail> messages(IMAPFolder inbox, Instant start, Instant end)
            throws MessagingException, IOException {
        // IMAP compares calendar dates. Fetch a wider range, then use the exact INTERNALDATE instant.
        var candidates = inbox.search(new AndTerm(
                new ReceivedDateTerm(ReceivedDateTerm.GE, Date.from(start.minus(2, ChronoUnit.DAYS))),
                new ReceivedDateTerm(ReceivedDateTerm.LT, Date.from(end.plus(2, ChronoUnit.DAYS)))));
        var profile = new FetchProfile();
        profile.add(FetchProfile.Item.ENVELOPE);
        profile.add(FetchProfile.Item.FLAGS);
        profile.add(UIDFolder.FetchProfileItem.UID);

        List<Mail> messages = new ArrayList<>();
        for (int first = 0; first < candidates.length; first += FETCH_BATCH) {
            var batch = Arrays.copyOfRange(candidates, first, Math.min(first + FETCH_BATCH, candidates.length));
            inbox.fetch(batch, profile);
            for (var candidate : batch) {
                var message = (IMAPMessage) candidate;
                var date = message.getReceivedDate();
                if (date == null) {
                    throw new Unavailable();
                }
                Instant received = date.toInstant();
                if (received.isBefore(start) || !received.isBefore(end)) {
                    continue;
                }
                long uid = inbox.getUID(message);
                if (uid <= 0) {
                    throw new Unavailable();
                }
                var from = message.getFrom();
                String sender = "";
                if (from != null && from.length > 0) {
                    sender = from[0] instanceof InternetAddress address ? address.toUnicodeString() : from[0].toString();
                }
                messages.add(new Mail(uid, received, message.isSet(Flags.Flag.SEEN), message.getMessageID(),
                        line(sender, 240), line(message.getSubject(), 300), preview(message, 0).text()));
            }
        }
        return messages.stream().sorted(Comparator.comparing(Mail::receivedAt).reversed().thenComparing(Mail::uid))
                .toList();
    }

    private static Preview preview(Part part, int depth) throws MessagingException, IOException {
        if (depth > 12 || Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition()) || part.getFileName() != null) {
            return Preview.EMPTY;
        }
        if (part.isMimeType("text/plain") || part.isMimeType("text/html")) {
            var type = new ContentType(part.getContentType());
            String charset = type.getParameter("charset");
            String text;
            try (var content = part.getInputStream()) {
                text = new String(content.readNBytes(PREVIEW_BYTES), charset(charset));
            }
            boolean plain = part.isMimeType("text/plain");
            return new Preview(line(plain ? text : Jsoup.parse(text).text(), 1200), plain);
        }
        if (part.isMimeType("multipart/*") && part.getContent() instanceof Multipart multipart) {
            Preview html = Preview.EMPTY;
            for (int i = 0; i < multipart.getCount(); i++) {
                Preview candidate = preview(multipart.getBodyPart(i), depth + 1);
                if (candidate.text().isEmpty()) {
                    continue;
                }
                if (candidate.plain()) {
                    return candidate;
                }
                if (html.text().isEmpty()) {
                    html = candidate;
                }
            }
            return html;
        }
        return Preview.EMPTY;
    }

    private static Charset charset(String name) {
        if (name != null) {
            try {
                return Charset.forName(MimeUtility.javaCharset(name));
            } catch (IllegalArgumentException ex) {
                // Some messages carry an unknown charset. Decode the excerpt as UTF-8 in that case.
            }
        }
        return StandardCharsets.UTF_8;
    }

    private static String line(String text, int limit) {
        if (text == null) {
            return "";
        }
        String normalized = WHITESPACE.matcher(text).replaceAll(" ").strip();
        int end = normalized.offsetByCodePoints(0, Math.min(limit, normalized.codePointCount(0, normalized.length())));
        return normalized.substring(0, end);
    }

    private record Preview(String text, boolean plain) {
        private static final Preview EMPTY = new Preview("", false);
    }
}
