package se.holyfivr.trainer.core.utils;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/* ========================================= BSON TREE ========================================= */
/*                                                                                               */
/* The campaign state inside a save (FHSaveData.GameState) is a standard BSON document:          */
/*                                                                                               */
/*   document: [int32 length][element...][0x00]   (length counts itself and the terminator)     */
/*   element:  [tag byte][key cstring][value]                                                   */
/*                                                                                               */
/* This class only interprets documents (0x03) and arrays (0x04). Every other value is kept as  */
/* its raw bytes, so decode + encode reproduces the input byte-for-byte. Edits replace a value  */
/* with new raw bytes; encode() recomputes every enclosing length, so edits may change sizes.   */
/* Anything unexpected throws IllegalArgumentException.                                          */
/* ============================================================================================= */

public final class BsonTree {

    public static final byte DOUBLE = 0x01;
    public static final byte STRING = 0x02;
    public static final byte DOCUMENT = 0x03;
    public static final byte ARRAY = 0x04;
    public static final byte BINARY = 0x05;
    public static final byte BOOLEAN = 0x08;
    public static final byte NULL = 0x0A;
    public static final byte INT32 = 0x10;

    private BsonTree() {
    }

    /* One key/value pair. Exactly one of raw / doc is set. */
    public static final class Element {
        private byte tag;
        private final String key;
        private byte[] raw;
        private Doc doc;

        Element(byte tag, String key, byte[] raw, Doc doc) {
            this.tag = tag;
            this.key = key;
            this.raw = raw;
            this.doc = doc;
        }

        public byte tag() {
            return tag;
        }

        public String key() {
            return key;
        }

        public Doc doc() {
            if (doc == null) {
                throw new IllegalArgumentException("Field '" + key + "' is not a document or array");
            }
            return doc;
        }

        public boolean isNull() {
            return tag == NULL;
        }

        public String asString() {
            if (tag != STRING) {
                throw new IllegalArgumentException("Field '" + key + "' is not a string");
            }
            int length = readInt(raw, 0);
            return new String(raw, 4, length - 1, StandardCharsets.UTF_8);
        }

        public boolean asBoolean() {
            if (tag != BOOLEAN) {
                throw new IllegalArgumentException("Field '" + key + "' is not a boolean");
            }
            return raw[0] != 0;
        }

        public int asInt() {
            if (tag != INT32) {
                throw new IllegalArgumentException("Field '" + key + "' is not an int32");
            }
            return readInt(raw, 0);
        }

        /* Binary payload without the length and subtype bytes (e.g. a 16-byte GUID) */
        public byte[] asBinary() {
            if (tag != BINARY) {
                throw new IllegalArgumentException("Field '" + key + "' is not binary");
            }
            int length = readInt(raw, 0);
            byte[] out = new byte[length];
            System.arraycopy(raw, 5, out, 0, length);
            return out;
        }

        public void setInt(int value) {
            byte[] bytes = new byte[4];
            writeInt(bytes, 0, value);
            replace(INT32, bytes);
        }

        public void setString(String value) {
            byte[] text = value.getBytes(StandardCharsets.UTF_8);
            byte[] bytes = new byte[4 + text.length + 1];
            writeInt(bytes, 0, text.length + 1);
            System.arraycopy(text, 0, bytes, 4, text.length);
            replace(STRING, bytes);
        }

        /* Keeps the original binary subtype */
        public void setBinary(byte[] value) {
            byte subtype = raw[4];
            byte[] bytes = new byte[5 + value.length];
            writeInt(bytes, 0, value.length);
            bytes[4] = subtype;
            System.arraycopy(value, 0, bytes, 5, value.length);
            replace(BINARY, bytes);
        }

        public void setNull() {
            replace(NULL, new byte[0]);
        }

        private void replace(byte newTag, byte[] newRaw) {
            tag = newTag;
            raw = newRaw;
            doc = null;
        }
    }

    /* A document or array: an ordered list of elements (arrays use keys "0", "1", ...) */
    public static final class Doc {
        private final List<Element> elements = new ArrayList<>();

        public List<Element> elements() {
            return elements;
        }

        public Element field(String key) {
            for (Element element : elements) {
                if (element.key.equals(key)) {
                    return element;
                }
            }
            throw new IllegalArgumentException("Missing save field '" + key + "'");
        }

        public boolean has(String key) {
            for (Element element : elements) {
                if (element.key.equals(key)) {
                    return true;
                }
            }
            return false;
        }

        /* Follows a path of keys through nested documents: path("A", "B") = this.A.B */
        public Element path(String... keys) {
            Doc current = this;
            Element element = null;
            for (int i = 0; i < keys.length; i++) {
                element = current.field(keys[i]);
                if (i < keys.length - 1) {
                    current = element.doc();
                }
            }
            return element;
        }

        /* Elements of an array, as documents (throws if an entry is not a document) */
        public List<Doc> documents() {
            List<Doc> out = new ArrayList<>();
            for (Element element : elements) {
                out.add(element.doc());
            }
            return out;
        }
    }

    /* ------------------------------------------------------------------ decode */

    /* Decodes the document starting at offset. Its end is offset + the stored length. */
    public static Doc decode(byte[] data, int offset) {
        Doc doc = new Doc();
        int length = readInt(data, offset);
        int end = offset + length;
        if (length < 5 || end > data.length || data[end - 1] != 0) {
            throw new IllegalArgumentException("Invalid BSON document length at " + offset);
        }
        int cursor = offset + 4;
        while (cursor < end - 1) {
            byte tag = data[cursor];
            int keyEnd = cursor + 1;
            while (keyEnd < end && data[keyEnd] != 0) {
                keyEnd++;
            }
            if (keyEnd >= end) {
                throw new IllegalArgumentException("Unterminated BSON key at " + cursor);
            }
            String key = new String(data, cursor + 1, keyEnd - cursor - 1, StandardCharsets.UTF_8);
            int valueStart = keyEnd + 1;
            if (tag == DOCUMENT || tag == ARRAY) {
                Doc child = decode(data, valueStart);
                doc.elements.add(new Element(tag, key, null, child));
                cursor = valueStart + readInt(data, valueStart);
            } else {
                int size = valueSize(data, tag, valueStart);
                if (valueStart + size > end - 1) {
                    throw new IllegalArgumentException("BSON value overruns its document at " + valueStart);
                }
                byte[] raw = new byte[size];
                System.arraycopy(data, valueStart, raw, 0, size);
                doc.elements.add(new Element(tag, key, raw, null));
                cursor = valueStart + size;
            }
        }
        if (cursor != end - 1) {
            throw new IllegalArgumentException("BSON document overrun at " + cursor);
        }
        return doc;
    }

    /* Length in bytes of the document stored at offset (its own length field) */
    public static int storedLength(byte[] data, int offset) {
        return readInt(data, offset);
    }

    private static int valueSize(byte[] data, byte tag, int at) {
        return switch (tag) {
            case 0x01, 0x09, 0x11, 0x12 -> 8;    // double, datetime, timestamp, int64
            case 0x02, 0x0D, 0x0E -> {            // string, javascript, symbol
                int n = readInt(data, at);
                if (n < 1) {
                    throw new IllegalArgumentException("Invalid BSON string length at " + at);
                }
                yield 4 + n;
            }
            case 0x05 -> {                        // binary: [len][subtype][bytes]
                int n = readInt(data, at);
                if (n < 0) {
                    throw new IllegalArgumentException("Invalid BSON binary length at " + at);
                }
                yield 5 + n;
            }
            case 0x07 -> 12;                      // ObjectId
            case 0x08 -> 1;                       // bool
            case 0x0A, (byte) 0xFF, 0x7F -> 0;    // null, min key, max key
            case 0x10 -> 4;                       // int32
            case 0x13 -> 16;                      // decimal128
            default -> throw new IllegalArgumentException(
                    String.format("Unsupported BSON type 0x%02x at %d", tag, at));
        };
    }

    /* ------------------------------------------------------------------ encode */

    public static byte[] encode(Doc doc) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (Element element : doc.elements) {
            body.write(element.tag);
            body.writeBytes(element.key.getBytes(StandardCharsets.UTF_8));
            body.write(0);
            body.writeBytes(element.doc != null ? encode(element.doc) : element.raw);
        }
        byte[] out = new byte[body.size() + 5];
        writeInt(out, 0, out.length);
        System.arraycopy(body.toByteArray(), 0, out, 4, body.size());
        return out;    // last byte is already 0x00
    }

    /* ------------------------------------------------------------------ helpers */

    static int readInt(byte[] data, int offset) {
        if (offset < 0 || offset + 4 > data.length) {
            throw new IllegalArgumentException("Short BSON field at " + offset);
        }
        return (data[offset] & 0xff) | ((data[offset + 1] & 0xff) << 8)
                | ((data[offset + 2] & 0xff) << 16) | ((data[offset + 3] & 0xff) << 24);
    }

    static void writeInt(byte[] data, int offset, int value) {
        data[offset] = (byte) value;
        data[offset + 1] = (byte) (value >>> 8);
        data[offset + 2] = (byte) (value >>> 16);
        data[offset + 3] = (byte) (value >>> 24);
    }
}
