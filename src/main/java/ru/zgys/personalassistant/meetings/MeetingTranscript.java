package ru.zgys.personalassistant.meetings;

import java.text.Normalizer;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

record MeetingTranscript(String filename, LocalDateTime startsAt, String title) {
    private static final Pattern NAME = Pattern.compile("([0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}-[0-9]{2}) (.+)\\.md");
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH-mm", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);

    static Optional<MeetingTranscript> fromFilename(String filename) {
        var matches = NAME.matcher(filename);
        if (!matches.matches()) {
            return Optional.empty();
        }
        String title = matches.group(2).strip();
        if (title.isEmpty() || title.chars().anyMatch(Character::isISOControl)) {
            return Optional.empty();
        }
        try {
            LocalDateTime startsAt = LocalDateTime.parse(matches.group(1), FILE_TIME);
            return startsAt.getYear() > 0 ? Optional.of(new MeetingTranscript(filename, startsAt, title))
                    : Optional.empty();
        } catch (DateTimeParseException ex) {
            return Optional.empty();
        }
    }

    String key() {
        return startsAt + " " + Normalizer.normalize(title, Normalizer.Form.NFC);
    }
}
