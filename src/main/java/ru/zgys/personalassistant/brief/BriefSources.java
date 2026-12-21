package ru.zgys.personalassistant.brief;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.zgys.personalassistant.mail.Inbox;

@Component
final class BriefSources {
    private static final Logger LOG = LoggerFactory.getLogger(BriefSources.class);
    private final Optional<CalDavCalendar> calendar;
    private final MeetingPreparation preparation;
    private final BriefMail mail;
    private final Executor worker;
    private final LongSupplier nanoTime;
    private final long timeout;

    BriefSources(Optional<CalDavCalendar> calendar, MeetingPreparation preparation, BriefMail mail,
            @Qualifier("telegramOperationWorkers") Executor worker, @Qualifier("telegramNanoTime") LongSupplier nanoTime,
            @Value("${assistant.brief.collection-timeout:PT45S}") Duration timeout) {
        this.calendar = calendar;
        this.preparation = preparation;
        this.mail = mail;
        this.worker = worker;
        this.nanoTime = nanoTime;
        this.timeout = timeout.toNanos();
        if (this.timeout <= 0) {
            throw new IllegalArgumentException("assistant.brief.collection-timeout должно быть больше нуля.");
        }
    }

    boolean configured() {
        return calendar.isPresent() || mail.configured();
    }

    List<Section> collect(Brief brief, String owner, Instant requestedAt) throws InterruptedException {
        long startedAt = nanoTime.getAsLong();
        LongSupplier remaining = () -> timeout - (nanoTime.getAsLong() - startedAt);
        var sources = new ArrayList<Source>();
        calendar.ifPresent(source -> sources.add(new Source("Встречи", "Календарь недоступен. Попробуйте позже.",
                remaining, result -> meetings(brief, source, result))));
        if (mail.configured()) {
            sources.add(new Source("Важные письма", BriefMail.MAIL_UNAVAILABLE, remaining,
                    result -> mail(owner, requestedAt, result)));
        }
        try {
            for (var source : sources) {
                worker.execute(source.task);
            }
            for (var source : sources) {
                source.await();
            }
        } finally {
            for (var source : sources) {
                source.sealAndCancel();
            }
        }
        // Only the accepted mail section may assign IDs in SQLite.
        return sources.stream().map(source -> new Section(source.title, source.accepted.get())).toList();
    }

    private void meetings(Brief brief, CalDavCalendar calendar, Source result) {
        try {
            var meetings = calendar.oneOffMeetingsOn(brief.date());
            if (result.offer(brief.meetingLines(meetings, Map.of()))
                    && meetings.stream().anyMatch(CalDavCalendar.Meeting::hasDescription)
                    && result.active()) {
                result.offer(brief.meetingLines(meetings, preparation.notes(meetings)));
            }
        } catch (CalDavCalendar.Unavailable ex) {
            LOG.warn("Не удалось получить встречи для брифа.");
        }
    }

    private void mail(String owner, Instant requestedAt, Source result) {
        try {
            var selection = mail.readManual(owner, requestedAt);
            if (selection.isEmpty() || selection.get().messages().isEmpty()) {
                result.offer(BriefMail.NO_IMPORTANT_MAIL);
            } else if (result.offer(BriefMail.CLASSIFICATION_UNAVAILABLE)) {
                result.offer(mail.prepare(owner, selection.get(), result::active));
            }
        } catch (Inbox.Unavailable ex) {
            LOG.warn("Не удалось получить входящие письма для брифа.");
        } catch (IllegalStateException ex) {
            LOG.warn("Не удалось прочитать почтовое окно брифа из SQLite.");
            result.offer(BriefMail.STORAGE_UNAVAILABLE);
        }
    }

    record Section(String title, String text) {}

    private static final class Source {
        private final String title;
        private final LongSupplier remaining;
        private final FutureTask<Void> task;
        private Supplier<String> accepted;
        private boolean sealed;

        Source(String title, String unavailable, LongSupplier remaining, Consumer<Source> collect) {
            this.title = title;
            this.remaining = remaining;
            accepted = () -> unavailable;
            task = new FutureTask<>(() -> {
                if (active()) {
                    collect.accept(this);
                }
            }, null);
        }

        synchronized boolean active() {
            return !sealed && !Thread.currentThread().isInterrupted() && remaining.getAsLong() > 0;
        }

        boolean offer(String text) {
            return offer(() -> text);
        }

        synchronized boolean offer(Supplier<String> content) {
            if (!active()) {
                return false;
            }
            accepted = content;
            return true;
        }

        void await() throws InterruptedException {
            try {
                task.get(Math.max(0, remaining.getAsLong()), NANOSECONDS);
            } catch (TimeoutException ex) {
                LOG.warn("Истекло время сбора раздела «{}».", title);
            } catch (ExecutionException ex) {
                if (!(ex.getCause() instanceof CancellationException)) {
                    LOG.warn("Не удалось собрать раздел «{}» ({}).", title, ex.getCause().getClass().getSimpleName());
                }
            }
        }

        void sealAndCancel() {
            synchronized (this) {
                sealed = true;
            }
            task.cancel(true);
        }
    }
}
