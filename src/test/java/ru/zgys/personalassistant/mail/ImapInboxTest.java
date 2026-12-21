package ru.zgys.personalassistant.mail;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import jakarta.mail.Session;
import org.junit.jupiter.api.Test;

class ImapInboxTest {
    @Test
    void readsBothFlagsAndOnlyPeeksAtBodiesInsideTheExactWindow() throws Exception {
        var properties = MailConfiguration.imapProperties();
        assertThat(properties).containsEntry("mail.imap.ssl.enable", "true")
                .containsEntry("mail.imap.ssl.checkserveridentity", "true");
        properties.setProperty("mail.imap.ssl.enable", "false");
        properties.setProperty("mail.imap.connectiontimeout", "3000");
        properties.setProperty("mail.imap.timeout", "3000");

        try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                var executor = Executors.newSingleThreadExecutor()) {
            server.setSoTimeout(3000);
            var commands = executor.submit(() -> replyToClient(server));
            var adapter = new ImapInbox(Session.getInstance(properties), server.getInetAddress().getHostAddress(),
                    server.getLocalPort(), "fixture@example.test", "fixture-password");
            var window = adapter.read(Instant.parse("2026-12-01T10:00:00Z"), Instant.parse("2026-12-01T11:00:00Z"));

            assertThat(window.account()).isEqualTo("fixture@example.test");
            assertThat(window.uidValidity()).isEqualTo(321);
            assertThat(window.messages()).containsExactly(
                    new Inbox.Mail(13, Instant.parse("2026-12-01T10:59:59Z"), false, "<mail-13@example.test>",
                            "team@example.test", "Unread message", "HTML text"),
                    new Inbox.Mail(12, Instant.parse("2026-12-01T10:00:00Z"), true, "<mail-12@example.test>",
                            "team@example.test", "Read message", "Plain text"));
            assertThat(commands.get(3, TimeUnit.SECONDS)).anyMatch(command -> command.startsWith("SEARCH SINCE ")
                    && command.contains(" BEFORE ")).contains("EXAMINE INBOX")
                    .noneMatch(command -> command.startsWith("SELECT ") || command.contains(" STORE ")
                            || command.startsWith("EXPUNGE") || command.contains("BODY["));
        }
    }

    private static List<String> replyToClient(ServerSocket server) throws IOException {
        try (var socket = server.accept();
                var input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                var output = new PrintWriter(socket.getOutputStream(), true, StandardCharsets.US_ASCII)) {
            socket.setSoTimeout(3000);
            var commands = new ArrayList<String>();
            send(output, "* OK [CAPABILITY IMAP4rev1 AUTH=PLAIN] fixture");
            String line;
            while ((line = input.readLine()) != null) {
                int gap = line.indexOf(' ');
                String tag = line.substring(0, gap);
                String command = line.substring(gap + 1);
                commands.add(command);
                if (command.equals("CAPABILITY")) {
                    send(output, "* CAPABILITY IMAP4rev1 AUTH=PLAIN");
                } else if (command.equals("AUTHENTICATE PLAIN")) {
                    send(output, "+");
                    input.readLine();
                } else if (command.equals("EXAMINE INBOX")) {
                    send(output, "* FLAGS (\\Seen)\r\n* 4 EXISTS\r\n* 0 RECENT\r\n* OK [UIDVALIDITY 321] fixture");
                    send(output, tag + " OK [READ-ONLY] fixture");
                    continue;
                } else if (command.startsWith("SEARCH ")) {
                    send(output, "* SEARCH 1 2 3 4");
                } else if (command.startsWith("FETCH 1:4 ") && command.contains("ENVELOPE INTERNALDATE")) {
                    send(output, envelope(1, "09:59:59 +0000", "Before window", "", 11));
                    send(output, envelope(2, "13:00:00 +0300", "Read message", "\\Seen", 12));
                    send(output, envelope(3, "05:59:59 -0500", "Unread message", "", 13));
                    send(output, envelope(4, "11:00:00 +0000", "At the end", "", 14));
                } else if (command.startsWith("FETCH 2 ") || command.startsWith("FETCH 3 ")) {
                    int number = command.charAt(6) - '0';
                    fetchBody(output, command, number);
                } else if (command.equals("LOGOUT")) {
                    send(output, "* BYE fixture\r\n" + tag + " OK done");
                    break;
                } else if (!command.equals("CLOSE")) {
                    send(output, tag + " BAD unexpected command");
                    throw new AssertionError("Unexpected IMAP command " + command);
                }
                send(output, tag + " OK done");
            }
            return commands;
        }
    }

    private static String envelope(int number, String time, String subject, String flags, long uid) {
        return ("* %d FETCH (ENVELOPE (NIL \"%s\" ((NIL NIL \"team\" \"example.test\")) "
                + "NIL NIL NIL NIL NIL NIL \"<mail-%d@example.test>\") INTERNALDATE \"01-Dec-2026 %s\" "
                + "RFC822.SIZE 256 FLAGS (%s) UID %d)").formatted(number, subject, uid, time, flags, uid);
    }

    private static void fetchBody(PrintWriter output, String command, int number) {
        String text = number == 2 ? "Plain text" : "<p>HTML text</p><script>hidden</script>";
        if (command.endsWith("(BODYSTRUCTURE)")) {
            String type = number == 2 ? "PLAIN" : "HTML";
            send(output, ("* %d FETCH (BODYSTRUCTURE (\"TEXT\" \"%s\" (\"CHARSET\" \"UTF-8\") "
                    + "NIL NIL \"8BIT\" %d 1))").formatted(number, type, text.length()));
        } else if (command.contains("BODY.PEEK[TEXT]<0.")) {
            send(output, "* %d FETCH (BODY[TEXT]<0> {%d}\r\n%s)".formatted(number, text.length(), text));
        } else {
            throw new AssertionError("Unexpected FETCH " + command);
        }
    }

    private static void send(PrintWriter output, String text) {
        output.print(text + "\r\n");
        output.flush();
    }
}
