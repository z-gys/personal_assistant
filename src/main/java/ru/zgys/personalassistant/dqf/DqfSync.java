package ru.zgys.personalassistant.dqf;

import java.io.IOException;
import java.sql.SQLException;
import java.time.InstantSource;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import ru.zgys.personalassistant.dqf.DqfStore.Note;
import ru.zgys.personalassistant.dqf.DqfStore.State;
import ru.zgys.personalassistant.obsidian.DqfFiles;

public final class DqfSync {
    private static final Logger LOG = LoggerFactory.getLogger(DqfSync.class);
    private static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");

    private final String owner;
    private final WikiTree wiki;
    private final DqfFiles files;
    private final DqfStore store;
    private final InstantSource clock;
    private final LocalTime syncTime;
    private LocalDate lastAttempt;

    DqfSync(String owner, WikiTree wiki, DqfFiles files, DqfStore store, InstantSource clock, LocalTime syncTime) {
        this.owner = owner;
        this.wiki = wiki;
        this.files = files;
        this.store = store;
        this.clock = clock;
        this.syncTime = syncTime;
    }

    @Scheduled(cron = "0 * * * * *", zone = "Europe/Moscow", scheduler = "dqfScheduler")
    public synchronized void syncDue() {
        var now = clock.instant().atZone(MOSCOW);
        var today = now.toLocalDate();
        if (now.toLocalTime().isBefore(syncTime) || today.equals(lastAttempt)) {
            return;
        }
        try {
            boolean claimed = store.claim(owner, today);
            lastAttempt = today;
            if (claimed) {
                // Finish any interrupted publication before reading today's tree.
                resumePending();
                refresh();
            }
        } catch (IOException | SQLException | RuntimeException ex) {
            LOG.warn("Не удалось обновить копии DQF ({}).", ex.getClass().getSimpleName());
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void resume() {
        try {
            resumePending();
        } catch (IOException | SQLException ex) {
            LOG.warn("Не удалось завершить публикацию DQF при запуске ({}).", ex.getClass().getSimpleName());
        }
    }

    private boolean resumePending() throws IOException, SQLException {
        var notes = store.pending(owner);
        if (notes.isEmpty()) {
            return false;
        }
        publish(notes, store.published(owner));
        return true;
    }

    public synchronized void sync() throws IOException, SQLException {
        if (!resumePending()) {
            refresh();
        }
    }

    private void refresh() throws IOException, SQLException {
        var published = store.published(owner);
        var notes = new ArrayList<Note>();
        for (var page : wiki.read()) {
            var previous = published.get(page.id());
            String path = DqfFiles.path(page.relativeSlug(), page.id());
            if (previous == null || page.revision() != previous.revision() || !page.url().equals(previous.url())
                    || !path.equals(previous.path()) || files.missing(path)) {
                notes.add(prepare(page, path));
            }
        }
        if (!notes.isEmpty()) {
            store.stage(owner, notes);
            publish(notes, published);
        }
    }

    private void publish(List<Note> notes, Map<Long, State> published) throws IOException, SQLException {
        for (var note : notes) {
            var state = note.state();
            var old = published.get(state.id());
            String digest = old != null && old.path().equals(state.path()) ? old.digest() : null;
            files.write(state.path(), note.markdown(), digest);
        }
        // Keep all old paths until every new copy is in place.
        for (var note : notes) {
            var state = note.state();
            var old = published.get(state.id());
            if (old != null && !old.path().equals(state.path())) {
                files.removeAfterMove(old.path(), old.digest());
            }
        }
        store.finish(owner);
    }

    private static Note prepare(WikiTree.Page page, String path) {
        String heading = page.title().isBlank() ? "" : "# " + page.title().replaceAll("\\R", " ") + "\n\n";
        String markdown = """
                ---
                wiki_page_id: %d
                last_revision_id: %d
                source_url: "%s"
                ---
                %s%s""".formatted(page.id(), page.revision(), page.url(), heading, page.content());
        return new Note(new State(page.id(), page.revision(), path, page.url(), DqfFiles.digest(markdown)), markdown);
    }
}
