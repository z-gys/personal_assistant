package ru.zgys.personalassistant.meetings;

import java.io.IOException;
import java.time.InstantSource;
import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.zgys.personalassistant.meetings.MeetingExtraction.Agreement;
import ru.zgys.personalassistant.meetings.MeetingExtraction.OwnerAction;
import ru.zgys.personalassistant.meetings.MeetingImportStore.PreparedMeeting;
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
            for (String filename : files.transcriptNames()) {
                MeetingTranscript.fromFilename(filename).ifPresent(transcript -> process(transcript, current));
            }
        } catch (IOException | RuntimeException ex) {
            LOG.warn("Не удалось проверить входящие транскрипты ({}).", ex.getClass().getSimpleName());
        }
        observed = current;
    }

    private void process(MeetingTranscript transcript, Map<String, MeetingFiles.Version> current) {
        try {
            if (store.contains(ownerId, transcript.key())) {
                return;
            }
            String filename = transcript.filename();
            var read = files.readTranscript(filename);
            if (read.isEmpty()) {
                return;
            }
            MeetingFiles.Reading reading = read.get();
            current.put(filename, reading.version());
            if (!reading.version().equals(observed.get(filename))) {
                return;
            }

            var summary = extraction.extract(reading.text());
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
