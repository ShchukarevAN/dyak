package io.github.dyak;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class TextInsertionTest {
    @Test
    public void androidLogMelMatchesDesktopReference() {
        float[] samples = new float[640];
        for (int index = 0; index < samples.length; index++) {
            samples[index] = (float) Math.sin(index * 2.0 * Math.PI * 440.0 / 16_000.0);
        }
        GigaAmTranscriber.Features features = GigaAmTranscriber.logMel(samples);
        float[] expected = {
                -8.437208f, -7.652851f, -7.65348f,
                -7.193342f, -6.408985f, -6.409614f,
                -6.72103f, -6.247567f, -6.246359f,
                -6.96429f, -6.490827f, -6.489619f,
        };
        assertEquals(3, features.frames);
        for (int index = 0; index < expected.length; index++) {
            assertEquals(expected[index], features.values[index], 0.002f);
        }
    }

    @Test
    public void insertsAtCursorWithoutReplacingExistingText() {
        TextInsertion.MergeResult result = TextInsertion.merge("привет мир", 6, 6, "большой");
        assertEquals("привет большой мир", result.text);
        assertEquals(14, result.cursor);
    }

    @Test
    public void replacesSelectionAndPreservesSuffix() {
        TextInsertion.MergeResult result = TextInsertion.merge("старый текст", 0, 6, "новый");
        assertEquals("новый текст", result.text);
        assertEquals(5, result.cursor);
    }

    @Test
    public void convertsSpokenPunctuation() {
        assertEquals("как дела?", TextInsertion.postprocess("как дела вопросительный знак"));
    }
}
