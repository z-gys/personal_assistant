package ru.zgys.personalassistant.model;

import java.util.Locale;
import java.util.regex.Pattern;

public final class RussianOutput {
    private static final Pattern SENTENCES = Pattern.compile("(?<=[.!?])\\s+|\\R+");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+(?:[./_+#-][\\p{L}\\p{N}]+)*");
    private static final Pattern RUSSIAN_WORD = Pattern.compile("(?iu)[а-яё]+(?:-[а-яё]+)*");
    private static final Pattern TECHNICAL_NAME = Pattern.compile(
            "[A-Za-z0-9][A-Za-z0-9.+#/_-]*(?: [A-Z][A-Za-z0-9.+#/_-]*){0,2}");

    public static boolean prose(String text) {
        boolean hasRussian = false;
        for (String sentence : SENTENCES.split(text)) {
            int russian = 0;
            int other = 0;
            var words = WORD.matcher(sentence);
            while (words.find()) {
                String word = words.group();
                if (RUSSIAN_WORD.matcher(word).matches()) {
                    russian++;
                } else if (word.chars().allMatch(Character::isLetter)
                        && !word.toUpperCase(Locale.ROOT).equals(word)
                        && word.substring(1).chars().noneMatch(Character::isUpperCase)) {
                    other++;
                }
            }
            if (other > russian) {
                return false;
            }
            hasRussian |= russian > 0;
        }
        return hasRussian;
    }

    public static boolean label(String title, String source) {
        return prose(title) || (TECHNICAL_NAME.matcher(title).matches() && source.contains(title));
    }

    private RussianOutput() {}
}
