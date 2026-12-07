package ru.zgys.personalassistant.meetings;

import java.text.Normalizer;
import java.util.ArrayList;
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
    private static final Pattern BINDING_PARTS = Pattern.compile(
            "(.+?)(?:\\s*\\(([^()]+)\\)(?::.*)?|\\s*(?:[:=–—]|\\s-\\s)\\s*(.+))");
    private static final Pattern INTRODUCTION = Pattern.compile("(?iu)^(?:это|я|меня зовут)\\s+");
    private static final Pattern PERSON = Pattern.compile("\\p{Lu}[\\p{L}'’-]*(?:\\s+\\p{Lu}[\\p{L}'’-]*){0,3}");
    private static final Pattern NON_EXECUTOR_PREFIX = Pattern.compile("(?U)(?:^|\\W)(?:для|вместо|или|либо)$");
    private static final Pattern BEFORE_TASK = Pattern.compile("^[,–—]?\\s*");
    private static final Pattern FIRST_PERSON = Pattern.compile("(?U)^(?:я\\b|[а-яё]{2,}[ую](?:сь)?\\b)");
    private static final Pattern PROMISE_PREFIX = Pattern.compile(
            "(?U)^(?:(?:хорошо|ладно|да|ок|окей|тогда|договорились|конечно|согласен|согласна)[,!. ]+)*(?:я )?$");
    private static final Pattern PROPOSAL = Pattern.compile("(?U)^(?:может(?: быть)?|предлагаю|давайте|если|вдруг|не|возможно)\\b");
    private static final Pattern NO_COMMITMENT = Pattern.compile("(?U)^(?:я )?(?:не|может|могут|могу|если|думаю|"
            + "слышал[аи]?|предлагаю|надеюсь|считаю|сказал[аи]?|хочу)\\b");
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

    record Binding(String label, String name, String quote) {}

    record Speakers(List<Binding> bindings, Set<String> ambiguousNames) {}

    Speakers speakers(String transcript) {
        if (names.isEmpty()) {
            return new Speakers(List.of(), Set.of());
        }
        Set<String> labels = new HashSet<>();
        transcript.lines().forEach(line -> {
            var turn = TURN.matcher(line);
            if (turn.lookingAt()) {
                String label = plainLabel(turn.group(1));
                var inline = INLINE_IDENTITY.matcher(label);
                labels.add(inline.matches() ? inline.group(1).strip() : label);
            }
        });
        List<Binding> bindings = new ArrayList<>();
        var firstLabels = new HashMap<String, String>();
        Set<String> ambiguous = new HashSet<>();
        transcript.lines().forEach(line -> {
            Binding binding = parseBinding(line, labels);
            if (binding != null) {
                bindings.add(binding);
                String first = firstLabels.putIfAbsent(binding.name(), binding.label());
                if (first != null && !first.equals(binding.label()) && !binding.name().contains(" ")) {
                    ambiguous.add(binding.name());
                }
            }
        });
        return new Speakers(bindings, ambiguous);
    }

    private Binding parseBinding(String raw, Set<String> labels) {
        if (raw.length() > 1200) {
            int colon = raw.indexOf(':', 0, 240);
            if (colon < 0) {
                return null;
            }
            raw = raw.substring(0, colon);
        }
        String line = LINE_PREFIX.matcher(raw).replaceFirst("").replace("**", "").replace("__", "")
                .strip().replaceFirst("[.!]$", "");
        var match = BINDING_PARTS.matcher(line);
        if (!match.matches()) {
            return null;
        }
        String left = match.group(1).strip();
        String right = match.group(2) != null ? match.group(2).strip() : match.group(3).strip();
        if (labels.contains(normalize(right)) && person(left)) {
            return new Binding(normalize(right), normalize(left), raw.strip());
        }
        String identity = INTRODUCTION.matcher(right).replaceFirst("");
        boolean negative = identity.regionMatches(true, 0, "не ", 0, 3) && person(identity.substring(3));
        if (labels.contains(normalize(left)) && (person(identity) || negative)) {
            return new Binding(normalize(left), normalize(identity), raw.strip());
        }
        return null;
    }

    private boolean person(String value) {
        return normalizedNames.contains(normalize(value))
                || (PERSON.matcher(value).matches() && !PROMISE_PREFIX.matcher(normalize(value) + ",").matches());
    }

    List<String> bindingHints(Speakers speakers) {
        List<String> hints = new ArrayList<>();
        int length = 0;
        for (var entry : speakers.bindings()) {
            if (normalizedNames.contains(entry.name()) && entry.quote().length() <= 240
                    && length + entry.quote().length() <= 1200) {
                hints.add(entry.quote());
                length += entry.quote().length();
            }
        }
        return hints;
    }

    boolean confirms(Proof proof, String transcript, int offset, Speakers speakers, Set<String> ambiguousNames) {
        String name = normalize(proof.assignee());
        String evidence = proof.evidence();
        if (!normalizedNames.contains(name) || ambiguousNames.contains(name) || evidence.isEmpty()
                || !evidence.contains(proof.task()) || evidence.endsWith("?")
                || NO_COMMITMENT.matcher(normalize(proof.task())).find()
                || !affirmativeAt(proof, transcript, offset)) {
            return false;
        }
        return switch (proof.kind()) {
            case "assignment" -> namedInAssignment(evidence, name, proof.assigneePhrase(), proof.task());
            case "promise" -> namedAsSpeaker(proof, name, speakers);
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

    private boolean namedAsSpeaker(Proof proof, String name, Speakers speakers) {
        var turn = TURN.matcher(proof.evidence());
        if (!turn.lookingAt() || !turn.group(2).contains(proof.task())) {
            return false;
        }
        String speech = normalize(turn.group(2));
        String action = normalize(proof.task());
        int at = speech.indexOf(action);
        if (at < 0 || !FIRST_PERSON.matcher(action).find()
                || !PROMISE_PREFIX.matcher(speech.substring(0, at).stripLeading()).matches()) {
            return false;
        }
        String label = plainLabel(turn.group(1));
        if (label.equals(name)) {
            return true;
        }
        var inline = INLINE_IDENTITY.matcher(label);
        boolean identified = false;
        if (inline.matches()) {
            label = inline.group(1).strip();
            identified = inline.group(2).strip().equals(name);
        }
        for (var entry : speakers.bindings()) {
            if (entry.label().equals(label)) {
                if (!normalizedNames.contains(entry.name())) {
                    return false;
                }
                identified |= entry.name().equals(name) && entry.quote().equals(proof.binding());
            }
        }
        return identified;
    }

    private static boolean affirmativeAt(Proof proof, String transcript, int offset) {
        String evidence = proof.evidence();
        int lineStart = transcript.lastIndexOf('\n', offset - 1) + 1;
        String prefix = transcript.substring(lineStart, offset);
        boolean promise = "promise".equals(proof.kind());
        if (promise && !LINE_PREFIX.matcher(prefix).matches()) {
            return false;
        }
        int after = offset + evidence.length();
        int lineEnd = transcript.indexOf('\n', after);
        String suffix = transcript.substring(after, lineEnd < 0 ? transcript.length() : lineEnd);
        var following = STATEMENT_END.matcher(suffix);
        if (!evidence.endsWith(".") && !evidence.endsWith("!") && following.find() && "?".equals(following.group())) {
            return false;
        }
        int beforeClause = Math.max(Math.max(prefix.lastIndexOf('.'), prefix.lastIndexOf('!')),
                Math.max(prefix.lastIndexOf(':'), prefix.lastIndexOf('?')));
        String clause = prefix.substring(beforeClause + 1) + evidence;
        return !PROPOSAL.matcher(normalize(clause)).find()
                && (promise || namedInAssignment(clause, normalize(proof.assignee()), proof.assigneePhrase(), proof.task()));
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
