package se.holyfivr.trainer.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.Test;

import se.holyfivr.trainer.core.utils.BsonTree;
import se.holyfivr.trainer.core.utils.NrbfReader;

class SavePartyEditorTest {

    private final SavePartyEditor editor = new SavePartyEditor();

    // name, class, level, gold, partyState, weekRetired
    private record Hero(String name, String classId, int level, int gold, int partyState, int weekRetired) {}

    private static final List<Hero> HEROES = List.of(
            new Hero("Void", "DeathwalkerID", 1, 0, 1, 0),
            new Hero("Little Guy", "BlinkbladeID", 2, 15, 0, 0),
            new Hero("Vegemite", "GeminateID", 1, 12, 0, 0),
            new Hero("Old Timer", "BoneshaperID", 3, 7, 1, 2));   // waiting to retire

    @Test
    void describesActivePartyAndBench() {
        SavePartyEditor.PartyView view = editor.describe(save(false, false, List.of(1, 2)));
        assertNull(view.reason());
        assertEquals(4, view.scenarioId());
        assertEquals(List.of("Little Guy", "Vegemite"), view.active().stream().map(SavePartyEditor.Member::name).toList());
        assertEquals(List.of(0), view.bench().stream().map(SavePartyEditor.Member::characterIndex).toList());
        assertEquals("Blinkblade", view.active().get(0).className());
    }

    @Test
    void swapsCharacterIntoScenario() throws Exception {
        byte[] source = save(false, false, List.of(1, 2));
        byte[] copy = source.clone();
        byte[] result = editor.swap(source, 1, 0);
        assertArrayEquals(copy, source, "input must not be modified");

        SavePartyEditor.PartyView view = editor.describe(result);
        assertNull(view.reason());
        assertEquals(List.of("Void", "Vegemite"), view.active().stream().map(SavePartyEditor.Member::name).toList());
        assertEquals(List.of(1), view.bench().stream().map(SavePartyEditor.Member::characterIndex).toList());

        // GameState: slot class/ID changed, battle goal choice cleared, party states exchanged
        NrbfReader nrbf = NrbfReader.parse(result);
        NrbfReader.ArrayObject gameState = (NrbfReader.ArrayObject) nrbf.resolve(nrbf.root().member("GameState"));
        BsonTree.Doc bson = BsonTree.decode(result, gameState.dataOffset);
        BsonTree.Doc slot = bson.path("ActiveScenario", "CharacterScenarioSettings").doc().documents().get(0);
        assertEquals("DeathwalkerID", slot.path("ClassID", "ID").asString());
        assertArrayEquals(guid(0), slot.path("CharacterID", "ID").asBinary());
        assertTrue(slot.field("SelectedBattleGoal").isNull());
        assertEquals(1, slot.field("DrawnBattleGoals").doc().elements().size());
        List<BsonTree.Doc> chars = bson.field("AllCharacters").doc().documents();
        assertEquals(0, chars.get(0).field("PartyState").asInt());
        assertEquals(1, chars.get(1).field("PartyState").asInt());
        assertEquals(gameState.dataLength, BsonTree.storedLength(result, gameState.dataOffset));
        assertEquals(result.length, nrbf.endOffset());

        // SlotAssignments and the header summary
        NrbfReader.ArrayObject slots = (NrbfReader.ArrayObject) nrbf.resolve(nrbf.root().member("SlotAssignments"));
        List<String> slotValues = slots.items.stream().map(i -> ((NrbfReader.Str) nrbf.resolve(i)).value()).toList();
        assertEquals(List.of(SavePartyEditor.guidString(guid(2)), SavePartyEditor.guidString(guid(0))), slotValues);
        assertEquals("DeathwalkerID", headerClass(result, 1));
        assertEquals(1, readInt(result, HEADER_SLOT + 128 + 64));
        assertEquals(0, readInt(result, HEADER_SLOT + 128 + 68));
        assertEquals("GeminateID", headerClass(result, 0));
    }

    @Test
    void swapCanBeReversed() {
        byte[] source = save(false, false, List.of(1, 2));
        byte[] there = editor.swap(source, 1, 0);
        byte[] back = editor.swap(there, 0, 1);
        // Only the cleared battle goal choice differs from the original
        SavePartyEditor.PartyView view = editor.describe(back);
        assertEquals(List.of("Little Guy", "Vegemite"), view.active().stream().map(SavePartyEditor.Member::name).toList());
    }

    @Test
    void refusesUnsafeSwaps() {
        byte[] source = save(false, false, List.of(1, 2));
        assertThrows(IllegalArgumentException.class, () -> editor.swap(source, 0, 1));   // out isn't in party
        assertThrows(IllegalArgumentException.class, () -> editor.swap(source, 1, 2));   // in already in party
        assertThrows(IllegalArgumentException.class, () -> editor.swap(source, 1, 3));   // retiring
        assertThrows(IllegalArgumentException.class, () -> editor.swap(source, 1, 9));   // out of range
        assertThrows(IllegalArgumentException.class, () -> editor.swap(source, 1, 1));
    }

    @Test
    void refusesSameClassTwice() {
        List<Hero> heroes = new ArrayList<>(HEROES);
        heroes.set(0, new Hero("Twin", "GeminateID", 1, 0, 1, 0));
        byte[] source = save(heroes, false, false, List.of(1, 2));
        assertThrows(IllegalArgumentException.class, () -> editor.swap(source, 1, 0));
    }

    @Test
    void unavailableOnceScenarioIsEntered() {
        assertNotNull(editor.describe(save(true, false, List.of(1, 2))).reason());
        assertNotNull(editor.describe(save(false, true, List.of(1, 2))).reason());
        assertThrows(IllegalArgumentException.class, () -> editor.swap(save(true, false, List.of(1, 2)), 1, 0));
        assertThrows(IllegalArgumentException.class, () -> editor.swap(save(false, true, List.of(1, 2)), 1, 0));
    }

    @Test
    void unavailableForNonSaves() {
        assertNotNull(editor.describe(new byte[2048]).reason());
    }

    @Test
    void bsonTreeRoundTripsExactly() {
        byte[] bson = campaign(HEROES, false, List.of(1, 2));
        assertArrayEquals(bson, BsonTree.encode(BsonTree.decode(bson, 0)));
    }

    @Test
    void formatsGuidsLikeDotNet() {
        byte[] id = Base64.getDecoder().decode("EY6laTSr/02DS+VsZTb3VA==");
        assertEquals("69a58e11-ab34-4dff-834b-e56c6536f754", SavePartyEditor.guidString(id));
    }

    /* Opt-in check against real saves: FH_PARTY_SAVE=<save> FH_PARTY_EXPECTED=<known-good edit>   */
    /* FH_PARTY_OUT / FH_PARTY_IN = the class IDs to swap. Skipped unless the variables are set.     */
    @Test
    void matchesKnownGoodRealSaveEdit() throws Exception {
        String savePath = System.getenv("FH_PARTY_SAVE");
        String expectedPath = System.getenv("FH_PARTY_EXPECTED");
        assumeTrue(savePath != null && expectedPath != null);
        byte[] source = Files.readAllBytes(Path.of(savePath));
        SavePartyEditor.PartyView view = editor.describe(source);
        assertNull(view.reason());
        int out = view.active().stream().filter(m -> m.classId().equals(System.getenv("FH_PARTY_OUT")))
                .findFirst().orElseThrow().characterIndex();
        int in = view.bench().stream().filter(m -> m.classId().equals(System.getenv("FH_PARTY_IN")))
                .findFirst().orElseThrow().characterIndex();
        assertArrayEquals(Files.readAllBytes(Path.of(expectedPath)), editor.swap(source, out, in));
    }

    /* ================================================================ synthetic save builder */

    private static final int HEADER_SIZE = 1028;
    private static final int HEADER_SLOT = 148;

    private static byte[] save(boolean entered, boolean inProgress, List<Integer> party) {
        return save(HEROES, entered, inProgress, party);
    }

    private static byte[] save(List<Hero> heroes, boolean entered, boolean inProgress, List<Integer> party) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        // Header: magic + one 128-byte slot per party member, in SlotAssignments order (reversed here)
        byte[] header = new byte[HEADER_SIZE];
        byte[] magic = "SSGK1.0.34780".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, header, 0, magic.length);
        List<Integer> slotOrder = new ArrayList<>(party);
        java.util.Collections.reverse(slotOrder);
        for (int s = 0; s < slotOrder.size(); s++) {
            Hero hero = heroes.get(slotOrder.get(s));
            byte[] cls = hero.classId().getBytes(StandardCharsets.US_ASCII);
            int at = HEADER_SLOT + 128 * s;
            System.arraycopy(cls, 0, header, at, cls.length);
            writeInt(header, at + 64, hero.level());
            writeInt(header, at + 68, hero.gold());
        }
        out.writeBytes(header);

        // BinaryFormatter stream: header, library, FHSaveData class, MessageEnd
        out.writeBytes(new byte[] {0, 1, 0, 0, 0, -1, -1, -1, -1, 1, 0, 0, 0, 0, 0, 0, 0});
        out.write(12);
        out.writeBytes(intBytes(2));
        lps(out, "Assembly-CSharp, Version=0.0.0.0");
        out.write(5);
        out.writeBytes(intBytes(1));
        lps(out, "FHSaveData");
        String[] names = {"SaveVersion", "GameState", "MapState", "SlotAssignments", "FastReloadState"};
        out.writeBytes(intBytes(names.length));
        for (String name : names) {
            lps(out, name);
        }
        out.writeBytes(new byte[] {0, 7, 2, 6, 2});   // Primitive, PrimitiveArray, Object, StringArray, Object
        out.writeBytes(new byte[] {8, 2});            // Int32, Byte
        out.writeBytes(intBytes(2));                  // library id
        out.writeBytes(intBytes(103));                // SaveVersion
        byte[] bson = campaign(heroes, entered, party);
        out.write(15);                                // GameState: ArraySinglePrimitive of Byte
        out.writeBytes(intBytes(6));
        out.writeBytes(intBytes(bson.length));
        out.write(2);
        out.writeBytes(bson);
        out.write(10);                                // MapState: null (unused by the editor)
        out.write(17);                                // SlotAssignments: ArraySingleString
        out.writeBytes(intBytes(8));
        out.writeBytes(intBytes(slotOrder.size()));
        int id = 20;
        for (int index : slotOrder) {
            out.write(6);
            out.writeBytes(intBytes(id++));
            lps(out, SavePartyEditor.guidString(guid(index)));
        }
        if (inProgress) {                             // FastReloadState
            out.write(6);
            out.writeBytes(intBytes(99));
            lps(out, "in scenario");
        } else {
            out.write(10);
        }
        out.write(11);
        return out.toByteArray();
    }

    private static byte[] campaign(List<Hero> heroes, boolean entered, List<Integer> party) {
        ByteArrayOutputStream settings = new ByteArrayOutputStream();
        for (int i = 0; i < party.size(); i++) {
            Hero hero = heroes.get(party.get(i));
            ByteArrayOutputStream s = new ByteArrayOutputStream();
            doc(s, 4, "DrawnBattleGoals", array(List.of(document(str("ID", "BG_Layabout")))));
            doc(s, 3, "SelectedBattleGoal", document(str("ID", "BG_Layabout")));
            doc(s, 3, "ClassID", document(str("ID", hero.classId())));
            doc(s, 3, "CharacterID", document(concat(binary("ID", guid(party.get(i))), bool("IsValid", true))));
            settings.writeBytes(element(3, Integer.toString(i), document(s.toByteArray())));
        }
        ByteArrayOutputStream scenario = new ByteArrayOutputStream();
        doc(scenario, 4, "CharacterScenarioSettings", terminate(settings.toByteArray()));
        scenario.writeBytes(bool("HasStartedBriefing", true));
        scenario.writeBytes(bool("HasEnteredScenario", entered));
        doc(scenario, 3, "ScenarioID", document(int32("ID", 4)));

        ByteArrayOutputStream characters = new ByteArrayOutputStream();
        for (int i = 0; i < heroes.size(); i++) {
            Hero hero = heroes.get(i);
            ByteArrayOutputStream c = new ByteArrayOutputStream();
            c.writeBytes(str("Name", hero.name()));
            c.writeBytes(int32("Experience", 10));
            c.writeBytes(int32("Level", hero.level()));
            c.writeBytes(int32("WeekRetired", hero.weekRetired()));
            c.writeBytes(int32("Gold", hero.gold()));
            c.writeBytes(int32("PartyState", hero.partyState()));
            doc(c, 3, "ClassID", document(str("ID", hero.classId())));
            doc(c, 3, "ID", document(concat(binary("ID", guid(i)), bool("IsValid", true))));
            characters.writeBytes(element(3, Integer.toString(i), document(c.toByteArray())));
        }

        ByteArrayOutputStream root = new ByteArrayOutputStream();
        doc(root, 3, "NextScenarioModifiers", document(int32("PartyDamage", 0)));
        doc(root, 3, "ActiveScenario", document(scenario.toByteArray()));
        doc(root, 4, "AllCharacters", terminate(characters.toByteArray()));
        root.writeBytes(str("Difficulty", "Hard"));
        return document(root.toByteArray());
    }

    private static byte[] guid(int index) {
        byte[] id = new byte[16];
        Arrays.fill(id, (byte) (0x10 + index));
        id[0] = (byte) index;
        return id;
    }

    private static String headerClass(byte[] data, int slot) {
        int at = HEADER_SLOT + 128 * slot;
        int end = at;
        while (data[end] != 0) {
            end++;
        }
        return new String(data, at, end - at, StandardCharsets.US_ASCII);
    }

    // ---- BSON element helpers. A "document" payload is [len][elements][0].
    private static byte[] document(byte[] elements) {
        return terminate(elements);
    }

    private static byte[] array(List<byte[]> docs) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < docs.size(); i++) {
            out.writeBytes(element(3, Integer.toString(i), docs.get(i)));
        }
        return terminate(out.toByteArray());
    }

    private static byte[] terminate(byte[] elements) {
        byte[] out = new byte[elements.length + 5];
        writeInt(out, 0, out.length);
        System.arraycopy(elements, 0, out, 4, elements.length);
        return out;
    }

    private static void doc(ByteArrayOutputStream out, int tag, String key, byte[] payload) {
        out.writeBytes(element(tag, key, payload));
    }

    private static byte[] element(int tag, String key, byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        out.writeBytes(key.getBytes(StandardCharsets.UTF_8));
        out.write(0);
        out.writeBytes(payload);
        return out.toByteArray();
    }

    private static byte[] str(String key, String value) {
        byte[] text = value.getBytes(StandardCharsets.UTF_8);
        return element(2, key, concat(intBytes(text.length + 1), text, new byte[] {0}));
    }

    private static byte[] int32(String key, int value) {
        return element(0x10, key, intBytes(value));
    }

    private static byte[] bool(String key, boolean value) {
        return element(8, key, new byte[] {(byte) (value ? 1 : 0)});
    }

    private static byte[] binary(String key, byte[] value) {
        return element(5, key, concat(intBytes(value.length), new byte[] {4}, value));
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    private static void lps(ByteArrayOutputStream out, String value) {
        byte[] text = value.getBytes(StandardCharsets.UTF_8);
        int n = text.length;
        while (n >= 0x80) {
            out.write((n & 0x7F) | 0x80);
            n >>>= 7;
        }
        out.write(n);
        out.writeBytes(text);
    }

    private static byte[] intBytes(int value) {
        byte[] out = new byte[4];
        writeInt(out, 0, value);
        return out;
    }

    private static void writeInt(byte[] data, int offset, int value) {
        data[offset] = (byte) value;
        data[offset + 1] = (byte) (value >>> 8);
        data[offset + 2] = (byte) (value >>> 16);
        data[offset + 3] = (byte) (value >>> 24);
    }

    private static int readInt(byte[] data, int offset) {
        return (data[offset] & 0xff) | ((data[offset + 1] & 0xff) << 8)
                | ((data[offset + 2] & 0xff) << 16) | ((data[offset + 3] & 0xff) << 24);
    }
}
