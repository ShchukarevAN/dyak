package io.github.dyak;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

public final class SentencePieceDecoderTest {
    @Test
    public void skipsLengthDelimitedTopLevelFieldsAfterPieces() throws Exception {
        byte[] piece = concat(
                new byte[]{0x0a, 0x01},
                "x".getBytes(StandardCharsets.UTF_8),
                new byte[]{0x15, 0, 0, 0, 0});
        byte[] model = concat(
                new byte[]{0x0a, (byte) piece.length}, piece,
                new byte[]{0x12, 0x03, 'a', 'b', 'c'});
        File file = File.createTempFile("dyak-tokenizer", ".model");
        try {
            try (FileOutputStream output = new FileOutputStream(file)) {
                output.write(model);
            }
            SentencePieceDecoder decoder = new SentencePieceDecoder(file);
            assertEquals(1, decoder.size());
        } finally {
            file.delete();
        }
    }

    private static byte[] concat(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) length += part.length;
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, result, offset, part.length);
            offset += part.length;
        }
        return result;
    }
}
