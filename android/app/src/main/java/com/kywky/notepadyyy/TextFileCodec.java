package com.kywky.notepadyyy;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Encoding detection and strict transcoding for text/log files.
 *
 * Detection order: BOM (UTF-8 / UTF-16LE / UTF-16BE), strict UTF-8,
 * then GBK as a fallback for legacy Chinese logs. Content that looks
 * binary is rejected instead of being shown as mojibake.
 */
final class TextFileCodec {

    static final class DecodedText {
        final String text;
        final String encoding;

        DecodedText(String text, String encoding) {
            this.text = text;
            this.encoding = encoding;
        }
    }

    static final class BinaryFileException extends Exception {
        BinaryFileException() {
            super("文件似乎是二进制文件，未将其作为文本打开。");
        }
    }

    private TextFileCodec() {}

    static DecodedText decode(byte[] bytes) throws BinaryFileException {
        if (startsWith(bytes, 0xEF, 0xBB, 0xBF)) {
            return new DecodedText(
                new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8),
                "utf-8"
            );
        }
        if (startsWith(bytes, 0xFF, 0xFE)) {
            return new DecodedText(
                new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE),
                "utf-16le"
            );
        }
        if (startsWith(bytes, 0xFE, 0xFF)) {
            return new DecodedText(
                new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE),
                "utf-16be"
            );
        }

        if (looksBinary(bytes)) {
            throw new BinaryFileException();
        }

        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
            return new DecodedText(text, "utf-8");
        } catch (CharacterCodingException notUtf8) {
            // Fall through to GBK, common for older Chinese log files.
        }

        try {
            String text = Charset.forName("GBK").newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
            return new DecodedText(text, "gbk");
        } catch (CharacterCodingException notGbk) {
            throw new BinaryFileException();
        }
    }

    /** Strict encode: throws instead of silently replacing characters. */
    static byte[] encode(String text, String encoding) throws CharacterCodingException {
        Charset charset = charsetFor(encoding);
        ByteBuffer buffer = charset.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .encode(CharBuffer.wrap(text));
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return bytes;
    }

    /** Lenient decode for appended tail bytes in a known encoding. */
    static String decodeTail(byte[] bytes, String encoding) {
        return new String(bytes, charsetFor(encoding));
    }

    static Charset charsetFor(String encoding) {
        if (encoding == null) {
            return StandardCharsets.UTF_8;
        }
        switch (encoding.toLowerCase()) {
            case "gbk":
                return Charset.forName("GBK");
            case "utf-16le":
                return StandardCharsets.UTF_16LE;
            case "utf-16be":
                return StandardCharsets.UTF_16BE;
            case "iso-8859-1":
                return StandardCharsets.ISO_8859_1;
            default:
                return StandardCharsets.UTF_8;
        }
    }

    /**
     * Number of trailing bytes that form an incomplete multi-byte
     * sequence, so a tail reader can hold them back until the writer
     * finishes the character. Only UTF-8 needs this in practice;
     * UTF-16 is handled by keeping the byte count even.
     */
    static int incompleteTailBytes(byte[] bytes, String encoding) {
        if (bytes.length == 0) {
            return 0;
        }
        String enc = encoding == null ? "utf-8" : encoding.toLowerCase();
        if (enc.startsWith("utf-16")) {
            return bytes.length % 2;
        }
        if (!enc.equals("utf-8")) {
            return 0;
        }
        for (int back = 1; back <= Math.min(4, bytes.length); back++) {
            int b = bytes[bytes.length - back] & 0xFF;
            if ((b & 0x80) == 0) {
                return 0; // ends with ASCII
            }
            if ((b & 0xC0) == 0xC0) {
                int expected = (b & 0xE0) == 0xC0 ? 2 : (b & 0xF0) == 0xE0 ? 3 : 4;
                return back < expected ? back : 0;
            }
        }
        return 0;
    }

    private static boolean startsWith(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if ((bytes[i] & 0xFF) != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static boolean looksBinary(byte[] bytes) {
        int sample = Math.min(bytes.length, 8192);
        int suspicious = 0;
        for (int i = 0; i < sample; i++) {
            int b = bytes[i] & 0xFF;
            if (b == 0) {
                return true;
            }
            if (b < 0x09 || (b > 0x0D && b < 0x20)) {
                suspicious++;
            }
        }
        return sample > 0 && suspicious * 100 / sample > 5;
    }
}
