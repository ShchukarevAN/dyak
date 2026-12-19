package io.github.dyak;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

final class SentencePieceDecoder {
    private final List<String> pieces;

    SentencePieceDecoder(File model) throws IOException {
        byte[] bytes;
        try (FileInputStream input = new FileInputStream(model);
             ByteArrayOutputStream output = new ByteArrayOutputStream((int) model.length())) {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = input.read(buffer)) >= 0) {
                if (count > 0) output.write(buffer, 0, count);
            }
            bytes = output.toByteArray();
        }
        pieces = parseModel(bytes);
        if (pieces.isEmpty()) throw new IOException("tokenizer.model не содержит токенов");
    }

    int size() {
        return pieces.size();
    }

    String decode(List<Integer> tokens) {
        StringBuilder text = new StringBuilder();
        for (int token : tokens) {
            text.append(token >= 0 && token < pieces.size() ? pieces.get(token) : "<unk>");
        }
        return text.toString().replace('\u2581', ' ').trim();
    }

    private static List<String> parseModel(byte[] model) throws IOException {
        List<String> result = new ArrayList<>();
        Cursor cursor = new Cursor();
        while (cursor.index < model.length) {
            long key = readVarint(model, cursor);
            int field = (int) (key >>> 3);
            int wire = (int) (key & 7);
            if (field == 1 && wire == 2) {
                int length = checkedLength(readVarint(model, cursor), model.length - cursor.index);
                result.add(parsePiece(model, cursor.index, length));
                cursor.index += length;
            } else {
                skip(model, cursor, wire);
            }
        }
        return result;
    }

    private static String parsePiece(byte[] model, int offset, int length) throws IOException {
        Cursor cursor = new Cursor();
        cursor.index = offset;
        int end = offset + length;
        String piece = "";
        while (cursor.index < end) {
            long key = readVarint(model, cursor);
            int field = (int) (key >>> 3);
            int wire = (int) (key & 7);
            if (field == 1 && wire == 2) {
                int size = checkedLength(readVarint(model, cursor), end - cursor.index);
                piece = new String(model, cursor.index, size, StandardCharsets.UTF_8);
                cursor.index += size;
            } else {
                skip(model, cursor, wire);
            }
        }
        if (cursor.index != end) throw new IOException("повреждён tokenizer.model");
        return piece;
    }

    private static long readVarint(byte[] bytes, Cursor cursor) throws IOException {
        long value = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            if (cursor.index >= bytes.length) throw new IOException("оборван protobuf");
            int next = bytes[cursor.index++] & 0xff;
            value |= (long) (next & 0x7f) << shift;
            if ((next & 0x80) == 0) return value;
        }
        throw new IOException("слишком длинный varint");
    }

    private static void skip(byte[] bytes, Cursor cursor, int wire) throws IOException {
        switch (wire) {
            case 0: readVarint(bytes, cursor); return;
            case 1: cursor.index += 8; break;
            case 2:
                int length = checkedLength(readVarint(bytes, cursor), bytes.length - cursor.index);
                cursor.index += length;
                break;
            case 5: cursor.index += 4; break;
            default: throw new IOException("неподдерживаемый protobuf wire type " + wire);
        }
        if (cursor.index > bytes.length) throw new IOException("оборван protobuf");
    }

    private static int checkedLength(long length, int available) throws IOException {
        if (length < 0 || length > available || length > Integer.MAX_VALUE) {
            throw new IOException("неверная длина protobuf");
        }
        return (int) length;
    }

    private static final class Cursor {
        int index;
    }
}
