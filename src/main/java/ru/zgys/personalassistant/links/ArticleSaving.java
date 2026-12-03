package ru.zgys.personalassistant.links;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import ru.zgys.personalassistant.links.ArticleDrafts.Draft;
import ru.zgys.personalassistant.links.ArticleLinkConfiguration.Summary;
import ru.zgys.personalassistant.obsidian.ArticleNotes;
import ru.zgys.personalassistant.telegram.TelegramApi.InlineButton;
import ru.zgys.personalassistant.telegram.TelegramHandler.Request;
import ru.zgys.personalassistant.telegram.TelegramOperation;
import ru.zgys.personalassistant.telegram.TelegramOperation.Reply;

@Configuration(proxyBeanMethods = false)
class ArticleSaving {
    static final Reply DUPLICATE = new Reply("Статья уже сохранена.");
    private static final Reply SAVED = new Reply("Сохранил статью в Obsidian.");
    private static final Reply UNAVAILABLE = new Reply("Это действие больше недоступно.");
    private static final String CHOOSE_SECTION = "Выберите раздел для статьи.";
    private static final String SECTION_UNAVAILABLE = "Этот раздел недоступен. Выберите другой.";
    private static final String ACTION = "art";
    private static final Pattern DRAFT_ID = Pattern.compile("[1-9a-z][0-9a-z]{0,12}");
    private static final Pattern CHOICE = Pattern.compile("[ps][0-9]{1,9}");
    private static final int PAGE_SIZE = 10;

    private final ArticleDrafts drafts;
    private final ArticleNotes notes;

    ArticleSaving(ArticleDrafts drafts, ArticleNotes notes) {
        this.drafts = drafts;
        this.notes = notes;
    }

    @Bean
    TelegramOperation.Callback articleDraftCallback() {
        return new TelegramOperation.Callback(ACTION, this::prepare);
    }

    synchronized Reply acceptSummary(Request request, String url, Summary summary, boolean needsConfirmation,
            Runnable beforeWrite) {
        var stored = drafts.find(request.ownerId(), request.updateId());
        if (stored.isPresent()) {
            return notes.alreadySaved(url, request.updateId()) ? DUPLICATE : offer(stored.get());
        }
        if (needsConfirmation) {
            if (notes.alreadySaved(url, request.updateId())) {
                return DUPLICATE;
            }
            beforeWrite.run();
            return offer(drafts.add(request.ownerId(), request.updateId(), url, summary.section(),
                    summary.title(), summary.points()));
        }
        return notes.saveIfNew(url, request.updateId(), summary.section(), summary.title(), summary.points(), beforeWrite)
                ? SAVED : DUPLICATE;
    }

    static Reply offer(Draft draft) {
        if (draft.completed()) {
            return DUPLICATE;
        }
        String label = sectionLabel(draft.shownSections().getFirst());
        return new Reply("Сохранить статью в раздел „" + label + "“?", List.of(
                List.of(button("Сохранить в „" + label + "“", draft, "s0")),
                List.of(button("Другой раздел", draft, "p0"))));
    }

    private TelegramOperation.PreparedResult prepare(Request request, String argument) {
        String[] parts = argument.split(":", -1);
        if (parts.length != 2 || !DRAFT_ID.matcher(parts[0]).matches()) {
            return () -> UNAVAILABLE;
        }
        long draftId;
        try {
            draftId = Long.parseLong(parts[0], 36);
        } catch (NumberFormatException ex) {
            return () -> UNAVAILABLE;
        }
        String choice = parts[1];
        if (!CHOICE.matcher(choice).matches()) {
            return () -> UNAVAILABLE;
        }
        boolean opensPage = choice.charAt(0) == 'p';
        int index = Integer.parseInt(choice.substring(1));
        return TelegramOperation.PreparedResult.guarded(beforeWrite ->
                respondToChoice(request, draftId, opensPage, index, beforeWrite));
    }

    private synchronized Reply respondToChoice(Request request, long draftId, boolean opensPage, int index,
            Runnable beforeWrite) {
        var stored = drafts.find(request.ownerId(), draftId);
        if (stored.isEmpty()) {
            return UNAVAILABLE;
        }
        Draft draft = stored.get();
        if (!opensPage && index >= draft.shownSections().size()) {
            return UNAVAILABLE;
        }
        if (draft.completed()) {
            return DUPLICATE;
        }
        if (!opensPage) {
            return save(request, draft, draft.shownSections().get(index), beforeWrite);
        }
        if (notes.alreadySaved(draft.url(), draftId)) {
            beforeWrite.run();
            drafts.complete(request.ownerId(), draftId, request.updateId());
            return DUPLICATE;
        }
        return sectionMenu(request, draft, index, CHOOSE_SECTION, beforeWrite);
    }

    private Reply save(Request request, Draft draft, String section, Runnable beforeWrite) {
        try {
            boolean saved = notes.saveIfNew(draft.url(), draft.commandUpdateId(), section, draft.title(), draft.points(),
                    beforeWrite);
            if (!saved) {
                beforeWrite.run();
            }
            drafts.complete(request.ownerId(), draft.commandUpdateId(), request.updateId());
            return saved ? new Reply("Сохранил статью в раздел „" + sectionLabel(section) + "“.") : DUPLICATE;
        } catch (ArticleNotes.SectionUnavailable ex) {
            return sectionMenu(request, draft, 0, SECTION_UNAVAILABLE, beforeWrite);
        }
    }

    private Reply sectionMenu(Request request, Draft draft, int page, String text, Runnable beforeWrite) {
        List<String> sections = notes.sections();
        if (sections.isEmpty()) {
            String empty = "В Obsidian сейчас нет подходящих разделов.";
            return new Reply(CHOOSE_SECTION.equals(text) ? empty : text + "\n" + empty);
        }
        int lastPage = (sections.size() - 1) / PAGE_SIZE;
        int currentPage = Math.min(page, lastPage);
        int start = currentPage * PAGE_SIZE;
        int end = start + Math.min(PAGE_SIZE, sections.size() - start);
        List<List<InlineButton>> keyboard = new ArrayList<>();
        List<String> shown = new ArrayList<>(draft.shownSections());
        for (String section : sections.subList(start, end)) {
            int index = shown.indexOf(section);
            if (index < 0) {
                index = shown.size();
                shown.add(section);
            }
            keyboard.add(List.of(button(sectionLabel(section), draft, "s" + index)));
        }
        if (shown.size() > draft.shownSections().size()) {
            beforeWrite.run();
            drafts.rememberSections(request.ownerId(), draft.commandUpdateId(), shown);
        }
        List<InlineButton> navigation = new ArrayList<>(2);
        if (currentPage > 0) {
            navigation.add(button("Назад", draft, "p" + (currentPage - 1)));
        }
        if (currentPage < lastPage) {
            navigation.add(button("Далее", draft, "p" + (currentPage + 1)));
        }
        if (!navigation.isEmpty()) {
            keyboard.add(List.copyOf(navigation));
        }
        return new Reply(text, List.copyOf(keyboard));
    }

    private static InlineButton button(String label, Draft draft, String choice) {
        return new InlineButton(label, ACTION + ":" + Long.toString(draft.commandUpdateId(), 36) + ":" + choice);
    }

    private static String sectionLabel(String section) {
        return section.replace("/", " / ");
    }
}
