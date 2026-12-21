package ru.zgys.personalassistant.mail;

import java.time.Instant;
import java.util.List;

@FunctionalInterface
public interface Inbox {
    Selection read(Instant start, Instant end);

    record Selection(String account, long uidValidity, List<Mail> messages) {
        public Selection {
            messages = List.copyOf(messages);
        }
    }

    record Mail(long uid, Instant receivedAt, boolean read, String messageId, String sender, String subject,
            String excerpt) {}

    final class Unavailable extends RuntimeException {}
}
