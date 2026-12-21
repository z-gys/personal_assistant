package ru.zgys.personalassistant.mail;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MailFeedbackTest {
    private static final String OWNER = "workspace-owner";
    private static final String LINK = "https://mail.360.yandex.ru/?uid=1001#/message/12345";
    private static final Instant NOW = Instant.parse("2026-12-21T07:00:00Z");

    @TempDir
    Path directory;

    @Test
    void redeliveryAfterRestartPreservesTheFirstReportAndItsTime() throws Exception {
        var feedback = open();
        assertThat(feedback.markMissed(OWNER, 41, LINK, NOW)).isTrue();

        var restarted = open();
        assertThat(restarted.markMissed(OWNER, 41, LINK, NOW.plusSeconds(5))).isTrue();
        assertThat(restarted.missedCount(OWNER, NOW)).isOne();
        assertThat(restarted.missedCount(OWNER, NOW.plusSeconds(5))).isOne();
    }

    @Test
    void countsOnlyTheOwnersReportsThroughTheRequestedTime() throws Exception {
        var feedback = open();
        feedback.markMissed(OWNER, 41, LINK, NOW);
        feedback.markMissed("other-owner", 41, LINK, NOW);
        feedback.markMissed(OWNER, 42,
                "https://mail.360.yandex.ru/?uid=001001#/message/98765432109876543210", NOW.plusMillis(1));

        assertThat(feedback.missedCount(OWNER, NOW.minusMillis(1))).isZero();
        assertThat(feedback.missedCount(OWNER, NOW)).isOne();
        assertThat(feedback.missedCount(OWNER, NOW.plusMillis(1))).isEqualTo(2);
        assertThat(feedback.missedCount("other-owner", NOW.plusMillis(1))).isOne();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "https://example.org/article",
            "http://mail.360.yandex.ru/?uid=1001#/message/12345",
            "https://mail.360.yandex.ru.example.org/?uid=1001#/message/12345",
            "https://user@mail.360.yandex.ru/?uid=1001#/message/12345",
            "https://mail.360.yandex.ru/#/message/12345",
            "https://mail.360.yandex.ru/?uid=abc#/message/12345",
            "https://mail.360.yandex.ru/?uid=1001&uid=1002#/message/12345",
            "https://mail.360.yandex.ru/?uid=1001#/message/",
            "https://mail.360.yandex.ru/?uid=1001#/message/-12345",
            "https://mail.360.yandex.ru/?uid=1001#/message/12 345",
            LINK + " " + LINK
    })
    void rejectsMalformedOrUnrelatedLinksWithoutRecordingFeedback(String argument) throws Exception {
        var feedback = open();
        assertThat(feedback.markMissed(OWNER, 41, argument, NOW)).isFalse();
        assertThat(feedback.missedCount(OWNER, NOW)).isZero();
    }

    private MailFeedback open() throws Exception {
        return new MailFeedback(directory.resolve("feedback.sqlite3").toString());
    }
}
