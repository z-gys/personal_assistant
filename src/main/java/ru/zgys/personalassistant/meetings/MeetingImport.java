package ru.zgys.personalassistant.meetings;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.time.Instant;
import java.time.InstantSource;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.zgys.personalassistant.meetings.MeetingExtraction.Agreement;
import ru.zgys.personalassistant.meetings.MeetingExtraction.OwnerAction;
import ru.zgys.personalassistant.meetings.MeetingImportStore.PreparedMeeting;
import ru.zgys.personalassistant.model.ModelException;
import ru.zgys.personalassistant.obsidian.MeetingFiles;
import ru.zgys.personalassistant.tasks.TaskStore;

@Component
class MeetingImport implements Runnable {
    private static final Logger LOG = LoggerFactory.getLogger(MeetingImport.class);

    private final String ownerId;
    private final MeetingFiles files;
    private final MeetingImportStore store;
    private final MeetingExtraction extraction;
    private final TaskStore tasks;
    private final InstantSource taskTime;
    private Map<String, MeetingFiles.Version> observed = Map.of();
    private final Map<String, Retry> retries = new HashMap<>();

    MeetingImport(@Value("${OWNER_ID:}") String ownerId, MeetingFiles files, MeetingImportStore store,
            MeetingExtraction extraction, TaskStore tasks, InstantSource taskTime) {
        this.ownerId = ownerId.strip();
        this.files = files;
        this.store = store;
        this.extraction = extraction;
        this.tasks = tasks;
        this.taskTime = taskTime;
    }

    @Override
    @Scheduled(fixedDelayString = "${assistant.meetings.import-interval:PT30S}", scheduler = "meetingImportScheduler")
    public synchronized void run() {
        Map<String, MeetingFiles.Version> current = new HashMap<>();
        try {
            for (PreparedMeeting meeting : store.pending(ownerId)) {
                tryPublish(meeting, true);
            }
            var filenames = files.transcriptNames();
            if (!filenames.isEmpty()) {
                var imported = store.importedKeys(ownerId);
                for (String filename : filenames) {
                    MeetingTranscript.fromFilename(filename).filter(transcript -> !imported.contains(transcript.key()))
                            .ifPresent(transcript -> process(transcript, current));
                }
            }
            retries.keySet().retainAll(new HashSet<>(filenames));
        } catch (IOException | RuntimeException ex) {
            LOG.warn("Не удалось проверить входящие транскрипты ({}).", ex.getClass().getSimpleName());
        }
        observed = current;
    }

    private void process(MeetingTranscript transcript, Map<String, MeetingFiles.Version> current) {
        String filename = transcript.filename();
        try {
            var stamp = files.stamp(filename);
            var retry = retries.get(filename);
            if (retry != null && stamp.equals(retry.stamp()) && taskTime.instant().isBefore(retry.after())) {
                var previous = observed.get(filename);
                if (previous != null) {
                    current.put(filename, previous);
                }
                return;
            }
            Optional<MeetingFiles.Reading> read;
            try {
                read = files.readTranscript(filename);
            } catch (MeetingFiles.TooLarge ex) {
                retries.put(filename, new Retry(stamp, 1, Instant.MAX));
                LOG.warn("Размер входного транскрипта превышает assistant.meetings.max-transcript-bytes.");
                return;
            } catch (CharacterCodingException ex) {
                retries.put(filename, new Retry(stamp, 1, taskTime.instant().plusSeconds(3600)));
                throw ex;
            }
            if (read.isEmpty()) {
                return;
            }
            MeetingFiles.Reading reading = read.get();
            current.put(filename, reading.version());
            if (!reading.version().equals(observed.get(filename))) {
                retries.remove(filename);
                return;
            }
            MeetingExtraction.Summary summary;
            try {
                summary = extraction.extract(reading.text());
            } catch (RuntimeException ex) {
                int attempt = retry == null ? 1 : Math.min(12, retry.attempt() + 1);
                boolean unavailable = ex instanceof ModelException failure
                        && failure.reason() == ModelException.Reason.UNAVAILABLE;
                long delay = !unavailable && attempt == 1 ? 0
                        : Math.min(3600, (unavailable ? 30L : 120L) << (attempt - 1));
                retries.put(filename, new Retry(stamp, attempt, taskTime.instant().plusSeconds(delay)));
                throw ex;
            }
            var latest = files.readTranscript(filename);
            if (latest.isEmpty() || !reading.version().equals(latest.get().version())) {
                current.remove(filename);
                return;
            }
            store.prepare(ownerId, transcript, summary).ifPresent(meeting -> tryPublish(meeting, false));
            current.remove(filename);
        } catch (IOException | RuntimeException ex) {
            LOG.warn("Не удалось извлечь итоги встречи ({}).", ex.getClass().getSimpleName());
        }
    }

    private record Retry(MeetingFiles.Stamp stamp, int attempt, Instant after) {}

    private void tryPublish(PreparedMeeting meeting, boolean recovering) {
        try {
            if (!recovering || !files.containsPublishedNote(meeting.id())) {
                var summary = meeting.summary();
                var note = new MeetingFiles.Note(meeting.title(), meeting.startsAt(), summary.topics(),
                        summary.agreements().stream().map(Agreement::text).toList());
                files.publish(meeting.id(), note);
            }
            var actions = meeting.summary().ownerActions().stream().map(OwnerAction::task).toList();
            tasks.addFromMeeting(ownerId, meeting.id(), actions, taskTime.instant());
            store.markPublished(ownerId, meeting.id());
        } catch (IOException | RuntimeException ex) {
            LOG.warn("Не удалось завершить публикацию итогов встречи ({}).", ex.getClass().getSimpleName());
        }
    }
}
