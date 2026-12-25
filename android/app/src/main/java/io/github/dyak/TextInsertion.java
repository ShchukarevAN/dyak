package io.github.dyak;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class TextInsertion {
    private static final Pattern WORD = Pattern.compile("^([^\\p{L}]*)([\\p{L}]+)([^\\p{L}]*)$");

    private TextInsertion() {}

    static String personalize(Context context, String input) {
        File profileFile = new File(context.getFilesDir(), "calibration/profile.json");
        try {
            JSONObject profile = new JSONObject(readUtf8(profileFile));
            String phrase = normalize(input);
            JSONObject phraseCorrections = profile.optJSONObject("phrase_corrections");
            JSONObject phraseCorrection = phraseCorrections == null
                    ? null : phraseCorrections.optJSONObject(phrase);
            if (phraseCorrection != null && phraseCorrection.has("to")) {
                return phraseCorrection.getString("to");
            }
            JSONObject corrections = profile.optJSONObject("word_corrections");
            if (corrections == null) return input;
            StringBuilder output = new StringBuilder();
            String[] tokens = input.split("\\s+");
            for (String token : tokens) {
                if (output.length() > 0) output.append(' ');
                Matcher matcher = WORD.matcher(token);
                if (!matcher.matches()) {
                    output.append(token);
                    continue;
                }
                JSONObject correction = corrections.optJSONObject(normalize(matcher.group(2)));
                if (correction == null || correction.optInt("count") < 2) {
                    output.append(token);
                } else {
                    output.append(matcher.group(1))
                            .append(correction.optString("to", matcher.group(2)))
                            .append(matcher.group(3));
                }
            }
            return output.toString();
        } catch (Exception ignored) {
            return input;
        }
    }

    private static String readUtf8(File file) throws Exception {
        try (FileInputStream input = new FileInputStream(file);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) >= 0) output.write(buffer, 0, count);
            return output.toString("UTF-8");
        }
    }

    static String normalize(String input) {
        return (input == null ? "" : input.toLowerCase(Locale.ROOT))
                .replace('ё', 'е')
                .replaceAll("[^\\p{IsCyrillic}a-z]+", " ")
                .trim()
                .replaceAll("\\s+", " ");
    }

    static String postprocess(String input) {
        String text = input == null ? "" : input.trim().replaceAll("\\s+", " ");
        text = text.replaceAll("(?iu)\\s+вопросительный знак(?=\\s|$)", "?");
        text = text.replaceAll("(?iu)\\s+восклицательный знак(?=\\s|$)", "!");
        text = text.replaceAll("(?iu)\\s+двоеточие(?=\\s|$)", ":");
        text = text.replaceAll("(?iu)\\s+точка(?=\\s|$)", ".");
        text = text.replaceAll("(?iu)\\s+запятая(?=\\s|$)", ",");
        text = text.replaceAll("(?iu)\\s+новая строка(?=\\s|$)", "\n");
        return text.trim();
    }

    static MergeResult merge(String existing, int selectionStart, int selectionEnd, String spoken) {
        String oldText = existing == null ? "" : existing;
        int start = selectionStart < 0 ? oldText.length() : Math.min(selectionStart, oldText.length());
        int end = selectionEnd < 0 ? start : Math.min(selectionEnd, oldText.length());
        if (start > end) {
            int swap = start;
            start = end;
            end = swap;
        }
        String text = postprocess(spoken);
        boolean needsLeadingSpace = start > 0
                && !Character.isWhitespace(oldText.charAt(start - 1))
                && !text.isEmpty()
                && ",.!?:;)".indexOf(text.charAt(0)) < 0;
        boolean needsTrailingSpace = end < oldText.length()
                && !Character.isWhitespace(oldText.charAt(end))
                && !text.isEmpty()
                && "([".indexOf(oldText.charAt(end)) < 0;
        String inserted = (needsLeadingSpace ? " " : "") + text + (needsTrailingSpace ? " " : "");
        String merged = oldText.substring(0, start) + inserted + oldText.substring(end);
        return new MergeResult(merged, start + inserted.length());
    }

    static final class MergeResult {
        final String text;
        final int cursor;

        MergeResult(String text, int cursor) {
            this.text = text;
            this.cursor = cursor;
        }
    }
}
