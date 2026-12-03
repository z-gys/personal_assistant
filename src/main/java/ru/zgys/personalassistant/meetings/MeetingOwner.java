package ru.zgys.personalassistant.meetings;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class MeetingOwner {
    private static final Pattern WHITESPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final String NAME_CHARACTER = "[\\p{L}\\p{M}\\p{N}\\p{Pc}\\p{Pd}'’]";
    private static final String LINE_MARKUP = "\\h*(?:[-*+>]\\h+)?(?:\\[[0-9:.]{1,14}]\\h*)?";
    private static final Pattern LINE_PREFIX = Pattern.compile(LINE_MARKUP, Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern TURN = Pattern.compile(LINE_MARKUP + "([^:\\n]+):\\s*([^\\n]+)",
            Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern INLINE_IDENTITY = Pattern.compile("(.+?)\\s*\\(([^()]+)\\)");
    private static final Pattern NON_EXECUTOR_PREFIX = Pattern.compile("(?U)(?:^|\\W)(?:для|вместо|или|либо)$");
    private static final Pattern BEFORE_TASK = Pattern.compile("^[,–—]?\\s*");
    private static final Pattern FIRST_PERSON = Pattern.compile("(?U)^(?:я\\b|[а-яё]{2,}[ую](?:сь)?\\b)");
    private static final Pattern PROPOSAL = Pattern.compile("(?U)^(?:может(?: быть)?|предлагаю|давайте)\\b");
    private static final Pattern NO_COMMITMENT = Pattern.compile("(?U)^(?:я )?(?:не|может|могут|могу|если)\\b");
    private static final Pattern NAME_GROUP = Pattern.compile("\\s+(?:и|вместе с)\\s+|\\s*,\\s*");
    private static final Pattern STATEMENT_END = Pattern.compile("[.!?]");
    private static final Pattern DELEGATION = Pattern.compile("(?U)\\s+(?:поручил[аи]?|поручено|поручаю)$");

    private final List<String> names;
    private final Set<String> normalizedNames;

    MeetingOwner(@Value("${assistant.meetings.owner-name:}") String name,
            @Value("${assistant.meetings.owner-aliases:}") String aliases) {
        names = Stream.concat(Stream.of(name), Arrays.stream(aliases.split(",")))
                .map(MeetingOwner::spaces).filter(value -> !value.isEmpty()).distinct().toList();
        normalizedNames = names.stream().map(MeetingOwner::normalize).collect(Collectors.toUnmodifiableSet());
    }

    List<String> names() {
        return names;
    }

    Set<String> ambiguousSpeakerNames(String transcript) {
        var firstLabels = new HashMap<String, String>();
        Set<String> ambiguous = new HashSet<>();
        transcript.lines().forEach(line -> {
            var turn = TURN.matcher(line);
            if (turn.lookingAt()) {
                var inline = INLINE_IDENTITY.matcher(plainLabel(turn.group(1)));
                if (inline.matches()) {
                    String name = inline.group(2).strip();
                    String label = inline.group(1).strip();
                    String first = firstLabels.putIfAbsent(name, label);
                    if (first != null && !first.equals(label)) {
                        ambiguous.add(name);
                    }
                }
            }
        });
        return ambiguous;
    }

    boolean confirms(Proof proof, String transcript, Set<String> ambiguousNames) {
        String name = normalize(proof.assignee());
        String evidence = proof.evidence();
        if (!normalizedNames.contains(name) || ambiguousNames.contains(name) || evidence.isEmpty()
                || !evidence.contains(proof.task()) || evidence.endsWith("?")
                || NO_COMMITMENT.matcher(normalize(proof.task())).find()
                || !hasAffirmativeOccurrence(evidence, transcript, "promise".equals(proof.kind()))) {
            return false;
        }
        return switch (proof.kind()) {
            case "assignment" -> namedInAssignment(evidence, name, proof.assigneePhrase(), proof.task());
            case "promise" -> namedAsSpeaker(evidence, name, proof.binding(), proof.task(), transcript);
            default -> false;
        };
    }

    private static boolean namedInAssignment(String evidence, String name, String assigneePhrase, String task) {
        String group = normalize(assigneePhrase);
        if (!evidence.contains(assigneePhrase) || !List.of(NAME_GROUP.split(group)).contains(name)) {
            return false;
        }
        String quote = normalize(evidence);
        var matches = wholeName(group).matcher(quote);
        Pattern action = wholeName(normalize(task));
        while (matches.find()) {
            String before = quote.substring(0, matches.start()).stripTrailing();
            String after = quote.substring(matches.end()).stripLeading();
            if (!NON_EXECUTOR_PREFIX.matcher(before).find()
                    && action.matcher(BEFORE_TASK.matcher(after).replaceFirst("")).lookingAt()) {
                return true;
            }
            var delegation = DELEGATION.matcher(before);
            if (delegation.find() && action.matcher(before.substring(0, delegation.start())).find()) {
                return true;
            }
        }
        return false;
    }

    private static boolean namedAsSpeaker(String evidence, String name, String binding, String task, String transcript) {
        var turn = TURN.matcher(evidence);
        if (!turn.lookingAt() || !turn.group(2).contains(task)) {
            return false;
        }
        String speech = normalize(turn.group(2));
        String action = normalize(task);
        if (!FIRST_PERSON.matcher(speech).find() || !FIRST_PERSON.matcher(action).find()) {
            return false;
        }
        String label = plainLabel(turn.group(1));
        if (label.equals(name)) {
            return true;
        }
        var inline = INLINE_IDENTITY.matcher(label);
        if (inline.matches()) {
            return inline.group(2).strip().equals(name);
        }
        return hasSpeakerBinding(label, name, binding, transcript);
    }

    private static boolean hasSpeakerBinding(String label, String name, String binding, String transcript) {
        if (binding.isEmpty() || !transcript.contains(binding)) {
            return false;
        }
        String marker = Pattern.quote(label);
        String person = Pattern.quote(name);
        String separator = "\\s*[:=–—-]\\s*";
        Pattern forward = Pattern.compile(marker + "(?:" + separator + "(?:это |я |меня зовут )?(.+)"
                + "|\\s*\\(([^()]+)\\))");
        String declaration = bindingLine(binding);
        var match = forward.matcher(declaration);
        boolean identifies = match.matches()
                ? (match.group(1) == null ? match.group(2) : match.group(1)).strip().equals(name)
                : declaration.matches(person + "(?:" + separator + marker + "|\\s*\\(" + marker + "\\))");
        return identifies && transcript.lines().map(MeetingOwner::bindingLine).anyMatch(declaration::equals);
    }

    private static String bindingLine(String line) {
        return plainLabel(LINE_PREFIX.matcher(line).replaceFirst("")).replaceFirst("[.!]$", "");
    }

    private static boolean hasAffirmativeOccurrence(String evidence, String transcript, boolean mustStartTurn) {
        for (int offset = transcript.indexOf(evidence); offset >= 0; offset = transcript.indexOf(evidence, offset + 1)) {
            int lineStart = transcript.lastIndexOf('\n', offset - 1) + 1;
            if (mustStartTurn && !LINE_PREFIX.matcher(transcript.substring(lineStart, offset)).matches()) {
                continue;
            }
            int afterEvidence = offset + evidence.length();
            int lineEnd = transcript.indexOf('\n', afterEvidence);
            String suffix = transcript.substring(afterEvidence, lineEnd < 0 ? transcript.length() : lineEnd);
            var following = STATEMENT_END.matcher(suffix);
            boolean question = !evidence.endsWith(".") && !evidence.endsWith("!")
                    && following.find() && "?".equals(following.group());
            String prefix = transcript.substring(lineStart, offset);
            int beforeClause = Math.max(prefix.lastIndexOf('.'), Math.max(prefix.lastIndexOf(':'), prefix.lastIndexOf('?')));
            String start = normalize(prefix.substring(beforeClause + 1) + evidence);
            if (!question && !PROPOSAL.matcher(start).find()) {
                return true;
            }
        }
        return false;
    }

    private static String plainLabel(String value) {
        return normalize(value.replace("**", "").replace("__", ""));
    }

    private static Pattern wholeName(String name) {
        return Pattern.compile("(?<!" + NAME_CHARACTER + ")" + Pattern.quote(name) + "(?!" + NAME_CHARACTER + ")");
    }

    static String normalize(String value) {
        return Normalizer.normalize(spaces(value), Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    private static String spaces(String value) {
        return WHITESPACE.matcher(value).replaceAll(" ").strip();
    }

    record Proof(String task, String assignee, String kind, String evidence, String binding, String assigneePhrase) {}
}
