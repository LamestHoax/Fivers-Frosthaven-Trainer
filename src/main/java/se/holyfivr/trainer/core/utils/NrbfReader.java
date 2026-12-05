package se.holyfivr.trainer.core.utils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/* ======================================== NRBF READER ======================================== */
/*                                                                                               */
/* Read-only parser for the .NET BinaryFormatter stream (MS-NRBF) that makes up a save file      */
/* after its 1 KB "SSGK" summary header. The root object is FHSaveData with the members          */
/* SaveVersion, CampaignID, ScenarioResult, GameState (byte[] holding the BSON campaign state),  */
/* MapState, SlotAssignments (string[] of party character GUIDs), StatsRepo, ScenarioStatsRepo   */
/* and FastReloadState.                                                                          */
/*                                                                                               */
/* NRBF records carry no lengths, so every record must be understood to find the next one. The  */
/* parser keeps the byte offset of each string and byte array so callers can patch them. It is   */
/* also used to check that an edited save still parses from start to MessageEnd.                 */
/* Anything unexpected throws IllegalArgumentException.                                          */
/* ============================================================================================= */

public final class NrbfReader {

    // SerializationHeaderRecord: [0x00][rootId=1][headerId=-1][major=1][minor=0]
    private static final byte[] STREAM_HEADER = {
            0x00, 0x01, 0x00, 0x00, 0x00, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF,
            0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00 };
    private static final int HEADER_SEARCH_LIMIT = 8192;

    /* ---------------------------------------------------------------- record model */

    public record Primitive(int type, Object value, int offset, int size) {}

    public record Ref(int idRef) {}

    public record Null(int count) {}

    /* A BinaryObjectString. valueOffset/valueLength locate the UTF-8 bytes (after the length prefix). */
    public record Str(int objectId, String value, int recordOffset, int valueOffset, int valueLength) {}

    public static final class ClassObject {
        public final int objectId;
        public final String className;
        public final List<String> memberNames;
        public final List<Object> values = new ArrayList<>();

        ClassObject(int objectId, String className, List<String> memberNames) {
            this.objectId = objectId;
            this.className = className;
            this.memberNames = memberNames;
        }

        public Object member(String name) {
            int index = memberNames.indexOf(name);
            if (index < 0) {
                throw new IllegalArgumentException("Missing member '" + name + "' on " + className);
            }
            return values.get(index);
        }
    }

    public static final class ArrayObject {
        public final int objectId;
        public final int recordOffset;
        public final List<Object> items = new ArrayList<>();
        // Only for byte[] (ArraySinglePrimitive of Byte): where the length field and bytes are
        public int lengthOffset = -1;
        public int dataOffset = -1;
        public int dataLength = -1;

        ArrayObject(int objectId, int recordOffset) {
            this.objectId = objectId;
            this.recordOffset = recordOffset;
        }
    }

    private record ClassMeta(String className, List<String> names, int[] types, Object[] infos) {}

    /* ---------------------------------------------------------------- state */

    private final byte[] d;
    private int p;
    private final Map<Integer, Object> objects = new HashMap<>();
    private final Map<Integer, ClassMeta> metadata = new HashMap<>();
    private int rootId;
    private int streamStart;

    private NrbfReader(byte[] data) {
        this.d = data;
    }

    /* Parses the stream (found after the summary header) through its MessageEnd record. */
    public static NrbfReader parse(byte[] data) {
        NrbfReader reader = new NrbfReader(data);
        reader.streamStart = findStreamStart(data);
        reader.p = reader.streamStart;
        reader.readStream();
        return reader;
    }

    public static int findStreamStart(byte[] data) {
        int limit = Math.min(data.length - STREAM_HEADER.length, HEADER_SEARCH_LIMIT);
        for (int i = 0; i <= limit; i++) {
            boolean match = true;
            for (int j = 0; j < STREAM_HEADER.length; j++) {
                if (data[i + j] != STREAM_HEADER[j]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return i;
            }
        }
        throw new IllegalArgumentException("No BinaryFormatter stream found in save");
    }

    public int streamStart() {
        return streamStart;
    }

    /* Offset just past the MessageEnd record */
    public int endOffset() {
        return p;
    }

    public ClassObject root() {
        Object root = objects.get(rootId);
        if (!(root instanceof ClassObject classObject)) {
            throw new IllegalArgumentException("Save root is not a class object");
        }
        return classObject;
    }

    /* Follows a MemberReference to its object; returns other values unchanged. */
    public Object resolve(Object value) {
        if (value instanceof Ref ref) {
            Object target = objects.get(ref.idRef());
            if (target == null) {
                throw new IllegalArgumentException("Dangling object reference " + ref.idRef());
            }
            return target;
        }
        return value;
    }

    /* ---------------------------------------------------------------- parsing */

    private void readStream() {
        if (u8() != 0x00) {
            throw new IllegalArgumentException("Missing BinaryFormatter header");
        }
        rootId = i32();
        p += 12;    // headerId, major, minor
        while (true) {
            Object record = record();
            if (record == END) {
                return;
            }
        }
    }

    private static final Object END = new Object();

    private Object record() {
        int offset = p;
        int type = u8();
        switch (type) {
            case 12 -> {                // BinaryLibrary
                i32();
                lps();
                return record();
            }
            case 4, 5 -> {              // (System)ClassWithMembersAndTypes
                int objectId = i32();
                String name = lps();
                int count = i32();
                List<String> names = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    names.add(lps());
                }
                int[] types = new int[count];
                Object[] infos = new Object[count];
                readTypeInfo(types, infos);
                if (type == 5) {
                    i32();              // libraryId
                }
                ClassMeta meta = new ClassMeta(name, names, types, infos);
                metadata.put(objectId, meta);
                return readValues(objectId, meta);
            }
            case 1 -> {                 // ClassWithId: reuses earlier metadata
                int objectId = i32();
                int metadataId = i32();
                ClassMeta meta = metadata.get(metadataId);
                if (meta == null) {
                    throw new IllegalArgumentException("Unknown class metadata " + metadataId);
                }
                return readValues(objectId, meta);
            }
            case 6 -> {                 // BinaryObjectString
                int objectId = i32();
                int length = varint();
                int valueOffset = p;
                String value = new String(d, p, length, StandardCharsets.UTF_8);
                p += length;
                Str str = new Str(objectId, value, offset, valueOffset, length);
                objects.put(objectId, str);
                return str;
            }
            case 9 -> {
                return new Ref(i32());
            }
            case 10 -> {
                return new Null(1);
            }
            case 13 -> {
                return new Null(u8());
            }
            case 14 -> {
                return new Null(i32());
            }
            case 8 -> {                 // MemberPrimitiveTyped
                return primitive(u8());
            }
            case 15 -> {                // ArraySinglePrimitive
                int objectId = i32();
                int lengthOffset = p;
                int length = i32();
                int primitiveType = u8();
                ArrayObject array = new ArrayObject(objectId, offset);
                if (primitiveType == 2) {
                    array.lengthOffset = lengthOffset;
                    array.dataOffset = p;
                    array.dataLength = length;
                    if (length < 0 || p + length > d.length) {
                        throw new IllegalArgumentException("Byte array overruns save at " + offset);
                    }
                    p += length;
                } else {
                    for (int i = 0; i < length; i++) {
                        array.items.add(primitive(primitiveType));
                    }
                }
                objects.put(objectId, array);
                return array;
            }
            case 16, 17 -> {            // ArraySingleObject / ArraySingleString
                int objectId = i32();
                int length = i32();
                ArrayObject array = new ArrayObject(objectId, offset);
                objects.put(objectId, array);
                readElements(array, length);
                return array;
            }
            case 7 -> {                 // BinaryArray
                int objectId = i32();
                int arrayType = u8();
                int rank = i32();
                long total = 1;
                for (int i = 0; i < rank; i++) {
                    total *= i32();
                }
                if (arrayType >= 3 && arrayType <= 5) {
                    p += 4 * rank;      // lower bounds
                }
                int[] types = new int[1];
                Object[] infos = new Object[1];
                readTypeInfo(types, infos);
                ArrayObject array = new ArrayObject(objectId, offset);
                objects.put(objectId, array);
                if (types[0] == 0) {
                    for (long i = 0; i < total; i++) {
                        array.items.add(primitive((Integer) infos[0]));
                    }
                } else {
                    readElements(array, total);
                }
                return array;
            }
            case 11 -> {
                return END;
            }
            default -> throw new IllegalArgumentException("Unsupported NRBF record type " + type + " at " + offset);
        }
    }

    private ClassObject readValues(int objectId, ClassMeta meta) {
        ClassObject object = new ClassObject(objectId, meta.className(), meta.names());
        objects.put(objectId, object);
        for (int i = 0; i < meta.types().length; i++) {
            if (meta.types()[i] == 0) {
                object.values.add(primitive((Integer) meta.infos()[i]));
            } else {
                object.values.add(record());
            }
        }
        return object;
    }

    private void readElements(ArrayObject array, long count) {
        long remaining = count;
        while (remaining > 0) {
            Object element = record();
            if (element == END) {
                throw new IllegalArgumentException("Stream ended inside an array");
            }
            array.items.add(element);
            remaining -= element instanceof Null n ? n.count() : 1;
        }
        if (remaining < 0) {
            throw new IllegalArgumentException("Null run overflows array " + array.objectId);
        }
    }

    private void readTypeInfo(int[] types, Object[] infos) {
        for (int i = 0; i < types.length; i++) {
            types[i] = u8();
        }
        for (int i = 0; i < types.length; i++) {
            infos[i] = switch (types[i]) {
                case 0, 7 -> u8();                  // Primitive / PrimitiveArray: primitive type
                case 3 -> lps();                    // SystemClass: class name
                case 4 -> {                         // Class: class name + library id
                    String name = lps();
                    i32();
                    yield name;
                }
                case 1, 2, 5, 6 -> null;            // String, Object, ObjectArray, StringArray
                default -> throw new IllegalArgumentException("Unknown NRBF member type " + types[i]);
            };
        }
    }

    private Primitive primitive(int type) {
        int offset = p;
        Object value;
        switch (type) {
            case 1 -> value = u8() != 0;                        // Boolean
            case 2, 10 -> value = u8();                         // Byte, SByte
            case 3 -> {                                         // Char (UTF-8)
                int b = d[p] & 0xff;
                int n = b < 0x80 ? 1 : b < 0xE0 ? 2 : b < 0xF0 ? 3 : 4;
                value = new String(d, p, n, StandardCharsets.UTF_8);
                p += n;
            }
            case 5, 18 -> value = lps();                        // Decimal, String
            case 7, 14 -> {                                     // Int16, UInt16
                value = (d[p] & 0xff) | ((d[p + 1] & 0xff) << 8);
                p += 2;
            }
            case 8, 11, 15 -> value = i32();                    // Int32, Single, UInt32
            case 6, 9, 12, 13, 16 -> {                          // Double, Int64, TimeSpan, DateTime, UInt64
                value = i64();
            }
            default -> throw new IllegalArgumentException("Unknown NRBF primitive type " + type + " at " + offset);
        }
        return new Primitive(type, value, offset, p - offset);
    }

    private int u8() {
        if (p >= d.length) {
            throw new IllegalArgumentException("Save ends inside a record");
        }
        return d[p++] & 0xff;
    }

    private int i32() {
        if (p + 4 > d.length) {
            throw new IllegalArgumentException("Save ends inside a record");
        }
        int v = (d[p] & 0xff) | ((d[p + 1] & 0xff) << 8) | ((d[p + 2] & 0xff) << 16) | ((d[p + 3] & 0xff) << 24);
        p += 4;
        return v;
    }

    private long i64() {
        long lo = i32() & 0xffffffffL;
        long hi = i32() & 0xffffffffL;
        return lo | (hi << 32);
    }

    private int varint() {
        int value = 0;
        int shift = 0;
        while (true) {
            int b = u8();
            value |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                break;
            }
            shift += 7;
            if (shift > 28) {
                throw new IllegalArgumentException("Invalid string length prefix at " + p);
            }
        }
        if (value < 0 || p + value > d.length) {
            throw new IllegalArgumentException("String overruns save at " + p);
        }
        return value;
    }

    private String lps() {
        int length = varint();
        String s = new String(d, p, length, StandardCharsets.UTF_8);
        p += length;
        return s;
    }
}
