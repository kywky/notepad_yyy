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
        // BOM branches decode strictly like the no-BOM path below:
        // lenient decoding would turn bad bytes into U+FFFD and a
        // later save would write the replacement char into the file.
        if (startsWith(bytes, 0xEF, 0xBB, 0xBF)) {
            return new DecodedText(decodeStrict(bytes, 3, StandardCharsets.UTF_8), "utf-8-bom");
        }
        if (startsWith(bytes, 0xFF, 0xFE)) {
            return new DecodedText(decodeStrict(bytes, 2, StandardCharsets.UTF_16LE), "utf-16le");
        }
        if (startsWith(bytes, 0xFE, 0xFF)) {
            return new DecodedText(decodeStrict(bytes, 2, StandardCharsets.UTF_16BE), "utf-16be");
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

    private static String decodeStrict(byte[] bytes, int offset, Charset charset)
            throws BinaryFileException {
        try {
            return charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset))
                .toString();
        } catch (CharacterCodingException bad) {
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
        // decode() only reports these encoding names when the file
        // carried a BOM, and the UTF-16LE/BE encoders do not write
        // one back. Without restoring it, a saved UTF-16 file is
        // full of NUL bytes and decode() rejects it as binary on
        // reopen -- the app could not reopen its own save.
        byte[] bom = bomFor(encoding);
        if (bom.length == 0) {
            return bytes;
        }
        byte[] out = new byte[bom.length + bytes.length];
        System.arraycopy(bom, 0, out, 0, bom.length);
        System.arraycopy(bytes, 0, out, bom.length, bytes.length);
        return out;
    }

    private static byte[] bomFor(String encoding) {
        if (encoding == null) {
            return new byte[0];
        }
        switch (encoding.toLowerCase()) {
            case "utf-8-bom":
                return new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
            case "utf-16le":
                return new byte[]{(byte) 0xFF, (byte) 0xFE};
            case "utf-16be":
                return new byte[]{(byte) 0xFE, (byte) 0xFF};
            default:
                return new byte[0];
        }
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
        if (enc.equals("gbk")) {
            // Walk GBK pairs from the chunk start (the tail offset
            // is always at a character boundary thanks to this
            // holdback); a lone lead byte at the end is half a
            // character the writer has not finished flushing.
            int i = 0;
            while (i < bytes.length) {
                int b = bytes[i] & 0xFF;
                if (b < 0x80) {
                    i++;
                } else if (i + 1 < bytes.length) {
                    i += 2;
                } else {
                    return 1;
                }
            }
            return 0;
        }
        if (!enc.startsWith("utf-8")) {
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
