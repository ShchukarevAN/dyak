package io.github.dyak;

final class TextInsertion {
    private TextInsertion() {}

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
