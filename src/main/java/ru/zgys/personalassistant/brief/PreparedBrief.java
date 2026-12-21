package ru.zgys.personalassistant.brief;

import static ru.zgys.personalassistant.telegram.TelegramApi.MAX_MESSAGE_LENGTH;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import ru.zgys.personalassistant.tasks.CompleteTaskAction;
import ru.zgys.personalassistant.telegram.TelegramApi.InlineButton;
import ru.zgys.personalassistant.telegram.TelegramApi.OutgoingMessage;

record PreparedBrief(List<OutgoingMessage> pages, Map<Integer, List<Long>> mailByPage) {
    private static final String TASK_SEPARATOR = "\n\n";
    private static final String TASKS_UNAVAILABLE = "Не удалось получить список задач. Попробуйте позже.";
    private static final int MAX_TASKS_PER_MESSAGE = 10;

    PreparedBrief {
        pages = List.copyOf(pages);
        mailByPage = Map.copyOf(mailByPage);
    }

    static PreparedBrief format(Brief brief, boolean tasksAvailable, List<BriefSources.Section> sections) {
        List<OutgoingMessage> pages = new ArrayList<>();
        if (tasksAvailable) {
            pages.addAll(messages(brief));
        } else {
            String prefix = sections.isEmpty() ? "" : brief.heading() + TASK_SEPARATOR;
            pages.add(new OutgoingMessage(prefix + TASKS_UNAVAILABLE, List.of()));
        }
        var mailByPage = new HashMap<Integer, List<Long>>();
        for (var section : sections) {
            appendSection(pages, brief, section, mailByPage);
        }
        return new PreparedBrief(pages, mailByPage);
    }

    private static void appendSection(List<OutgoingMessage> pages, Brief brief, BriefSources.Section section,
            Map<Integer, List<Long>> mailByPage) {
        int limit = MAX_MESSAGE_LENGTH - brief.heading().length() - section.title().length()
                - 2 * TASK_SEPARATOR.length();
        // Keep each mail ID and its subject on the same Telegram page.
        for (int i = 0; i < section.lines().size(); ) {
            var text = new StringBuilder();
            var ids = new ArrayList<Long>();
            while (i < section.lines().size()) {
                var line = section.lines().get(i);
                if (!text.isEmpty()) {
                    if (text.length() + 1 + line.text().length() > limit) {
                        break;
                    }
                    text.append('\n');
                }
                text.append(line.text());
                if (line.mailId() != null) {
                    ids.add(line.mailId());
                }
                i++;
            }
            appendSectionPage(pages, brief, section.title(), text.toString());
            if (!ids.isEmpty()) {
                mailByPage.put(pages.size() - 1, List.copyOf(ids));
            }
        }
    }

    private static void appendSectionPage(List<OutgoingMessage> messages, Brief brief, String title, String lines) {
        var last = messages.getLast();
        String section = title + TASK_SEPARATOR + lines;
        if (last.text().length() + TASK_SEPARATOR.length() + section.length() <= MAX_MESSAGE_LENGTH) {
            messages.set(messages.size() - 1,
                    new OutgoingMessage(last.text() + TASK_SEPARATOR + section, last.keyboard()));
        } else {
            String heading = brief.heading() + TASK_SEPARATOR + title;
            appendPages(messages, heading, heading, lines, List.of());
        }
    }

    private static List<OutgoingMessage> messages(Brief brief) {
        if (brief.openTasks().isEmpty()) {
            return List.of(new OutgoingMessage(brief.heading() + "\n\nОткрытых задач нет.", List.of()));
        }

        String heading = brief.heading() + "\n\nОткрытые задачи";
        List<OutgoingMessage> messages = new ArrayList<>();
        StringBuilder text = new StringBuilder(heading);
        List<List<InlineButton>> keyboard = new ArrayList<>();
        for (var task : brief.openTasks()) {
            if (!keyboard.isEmpty() && (keyboard.size() == MAX_TASKS_PER_MESSAGE || !fits(text.length(), task))) {
                messages.add(new OutgoingMessage(text.toString(), keyboard));
                text.setLength(heading.length());
                keyboard.clear();
            }
            if (fits(heading.length(), task)) {
                text.append(TASK_SEPARATOR).append(task.text());
                keyboard.add(List.of(CompleteTaskAction.button(task.taskId())));
            } else {
                appendLongTask(messages, heading, task);
            }
        }
        if (!keyboard.isEmpty()) {
            messages.add(new OutgoingMessage(text.toString(), keyboard));
        }
        return messages;
    }

    private static boolean fits(int currentLength, Brief.TaskLine task) {
        return task.text().length() <= MAX_MESSAGE_LENGTH - currentLength - TASK_SEPARATOR.length();
    }

    private static void appendLongTask(List<OutgoingMessage> messages, String heading, Brief.TaskLine task) {
        appendPages(messages, heading, "Продолжение задачи №" + task.taskId(), task.text(),
                List.of(List.of(CompleteTaskAction.button(task.taskId()))));
    }

    private static void appendPages(List<OutgoingMessage> messages, String heading, String continuation, String text,
            List<List<InlineButton>> firstKeyboard) {
        for (int start = 0; start < text.length(); ) {
            boolean first = start == 0;
            String prefix = (first ? heading : continuation) + TASK_SEPARATOR;
            int end = start + Math.min(text.length() - start, MAX_MESSAGE_LENGTH - prefix.length());
            if (end < text.length() && Character.isSurrogatePair(text.charAt(end - 1), text.charAt(end))) {
                end--;
            }
            messages.add(new OutgoingMessage(prefix + text.substring(start, end), first ? firstKeyboard : List.of()));
            start = end;
        }
    }
}
