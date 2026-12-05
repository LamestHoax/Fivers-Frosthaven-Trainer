package se.holyfivr.trainer.core;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.springframework.stereotype.Component;

import se.holyfivr.trainer.core.utils.BsonTree;
import se.holyfivr.trainer.core.utils.BsonTree.Doc;
import se.holyfivr.trainer.core.utils.BsonTree.Element;
import se.holyfivr.trainer.core.utils.NrbfReader;
import se.holyfivr.trainer.core.utils.NrbfReader.ArrayObject;
import se.holyfivr.trainer.core.utils.NrbfReader.ClassObject;
import se.holyfivr.trainer.core.utils.NrbfReader.Null;
import se.holyfivr.trainer.core.utils.NrbfReader.Str;

/* ===================================== SAVE PARTY EDITOR ===================================== */
/*                                                                                               */
/* Swaps a character in or out of the party of the save's active scenario, before the scenario   */
/* is entered. This is what a forced (linked) scenario doesn't let you do in game.               */
/*                                                                                               */
/* A save file is laid out as:                                                                   */
/*   [~1 KB "SSGK" header]  load-screen summary, incl. one 128-byte slot per party member:       */
/*                          class ID text (64 bytes, NUL padded), level (+64), gold (+68)        */
/*   [BinaryFormatter stream of FHSaveData]                                                      */
/*      GameState        byte[] with the BSON campaign state (what the other editors patch)     */
/*      MapState         engine-side copy of the party, rebuilt by the game from GameState     */
/*      SlotAssignments  string[] with the party members' character GUIDs                       */
/*      FastReloadState  non-null while a scenario is in progress                               */
/*                                                                                               */
/* A swap changes, in GameState:                                                                 */
/*   - ActiveScenario.CharacterScenarioSettings[slot]: ClassID and CharacterID of the newcomer,  */
/*     SelectedBattleGoal cleared (the drawn battle goals stay, the newcomer picks one)          */
/*   - AllCharacters[*].PartyState of both characters (their values are exchanged)              */
/* and outside it:                                                                               */
/*   - the GUID string in SlotAssignments (same length, patched in place)                        */
/*   - the header slot's class ID, level and gold                                                */
/*   - the GameState byte[] length, since the BSON is re-encoded (sizes may change)              */
/* MapState is left alone: the game rebuilds it from GameState (verified in game).               */
/*                                                                                               */
/* The result is parsed again and checked before it is returned. Anything unexpected throws      */
/* IllegalArgumentException and the input array is never modified.                              */
/* ============================================================================================= */

@Component
public class SavePartyEditor {

    private static final int HEADER_CLASS_FIELD = 64;   // class ID text, NUL padded
    private static final int HEADER_LEVEL = 64;         // int32 after the class field
    private static final int HEADER_GOLD = 68;          // int32 after the level

    public record Member(int characterIndex, String name, String classId) {
        public String className() {
            return classId.endsWith("ID") ? classId.substring(0, classId.length() - 2) : classId;
        }
    }

    /* What the Party tab shows. If reason is non-null, no swap is possible and the lists are empty. */
    public record PartyView(Integer scenarioId, List<Member> active, List<Member> bench, String reason) {
        public static PartyView unavailable(String reason) {
            return new PartyView(null, List.of(), List.of(), reason);
        }
    }

    /* Everything a swap needs, located in one pass. All offsets refer to the parsed byte array. */
    private record SaveLayout(NrbfReader nrbf, ArrayObject gameState, Doc bson, List<Doc> characters,
            List<Doc> settings, List<Str> slotStrings, int scenarioId) {}

    /* ======================================================================== */
    /* Describes the active scenario's party and the characters that could be  */
    /* swapped in. Never throws: an unsupported save returns a reason instead.  */
    /* ======================================================================== */
    public PartyView describe(byte[] data) {
        try {
            SaveLayout layout = locate(data);
            List<Member> active = new ArrayList<>();
            List<byte[]> activeIds = new ArrayList<>();
            for (Doc setting : layout.settings) {
                byte[] id = setting.path("CharacterID", "ID").asBinary();
                int index = indexOfCharacter(layout.characters, id);
                Doc character = layout.characters.get(index);
                active.add(member(index, character));
                activeIds.add(id);
            }
            List<Member> bench = new ArrayList<>();
            for (int i = 0; i < layout.characters.size(); i++) {
                Doc character = layout.characters.get(i);
                byte[] id = characterId(character);
                boolean inParty = activeIds.stream().anyMatch(a -> Arrays.equals(a, id));
                if (!inParty && isAvailable(character)) {
                    bench.add(member(i, character));
                }
            }
            return new PartyView(layout.scenarioId, active, bench, null);
        } catch (IllegalArgumentException e) {
            return PartyView.unavailable(e.getMessage());
        }
    }

    /* ======================================================================== */
    /* Returns a copy of the save where character inIndex takes the active-     */
    /* scenario slot of character outIndex (indexes into AllCharacters).        */
    /* ======================================================================== */
    public byte[] swap(byte[] data, int outIndex, int inIndex) {
        SaveLayout layout = locate(data);
        List<Doc> characters = layout.characters;
        if (outIndex < 0 || outIndex >= characters.size() || inIndex < 0 || inIndex >= characters.size()
                || outIndex == inIndex) {
            throw new IllegalArgumentException("Character index is outside the save");
        }
        Doc outgoing = characters.get(outIndex);
        Doc incoming = characters.get(inIndex);
        byte[] outId = characterId(outgoing);
        byte[] inId = characterId(incoming);
        String outClass = classId(outgoing);
        String inClass = classId(incoming);
        if (!isAvailable(incoming)) {
            throw new IllegalArgumentException("That character is retired");
        }

        // The outgoing character must hold exactly one scenario slot; the incoming one none,
        // and the incoming class must not already be in the party (one character per class)
        Doc slot = null;
        for (Doc setting : layout.settings) {
            byte[] id = setting.path("CharacterID", "ID").asBinary();
            String settingClass = setting.path("ClassID", "ID").asString();
            if (Arrays.equals(id, outId)) {
                if (slot != null || !settingClass.equals(outClass)) {
                    throw new IllegalArgumentException("Scenario slot doesn't match the character");
                }
                slot = setting;
            } else if (Arrays.equals(id, inId)) {
                throw new IllegalArgumentException("That character is already in the scenario");
            } else if (settingClass.equals(inClass)) {
                throw new IllegalArgumentException("That class is already in the scenario");
            }
        }
        if (slot == null) {
            throw new IllegalArgumentException("That character is not in the active scenario");
        }

        // SlotAssignments: exactly one entry with the outgoing GUID, none with the incoming one
        String outGuid = guidString(outId);
        String inGuid = guidString(inId);
        Str slotString = null;
        for (Str s : layout.slotStrings) {
            if (s.value().equals(outGuid)) {
                if (slotString != null) {
                    throw new IllegalArgumentException("Character appears twice in the party slots");
                }
                slotString = s;
            } else if (s.value().equals(inGuid)) {
                throw new IllegalArgumentException("Party slots already contain that character");
            }
        }
        if (slotString == null || slotString.valueLength() != outGuid.length()) {
            throw new IllegalArgumentException("Party slots don't match the active scenario");
        }

        int headerSlot = headerSlot(data, layout.nrbf.streamStart(), outClass);
        byte[] inClassBytes = inClass.getBytes(StandardCharsets.US_ASCII);
        if (inClassBytes.length >= HEADER_CLASS_FIELD) {
            throw new IllegalArgumentException("Class ID too long for the save header");
        }

        // ---- edit the BSON tree
        slot.path("ClassID", "ID").setString(inClass);
        slot.path("CharacterID", "ID").setBinary(inId);
        if (slot.has("SelectedBattleGoal")) {
            slot.field("SelectedBattleGoal").setNull();
        }
        Element outState = outgoing.field("PartyState");
        Element inState = incoming.field("PartyState");
        int outValue = outState.asInt();
        int inValue = inState.asInt();
        outState.setInt(inValue);
        inState.setInt(outValue);
        byte[] newBson = BsonTree.encode(layout.bson);

        // ---- patch the parts outside the BSON on a copy (none of them lies inside it)
        ArrayObject gameState = layout.gameState;
        int bsonStart = gameState.dataOffset;
        int bsonEnd = bsonStart + gameState.dataLength;
        boolean slotInsideBson = slotString.valueOffset() < bsonEnd
                && slotString.valueOffset() + outGuid.length() > bsonStart;
        if (slotInsideBson || headerSlot + HEADER_GOLD + 4 > layout.nrbf.streamStart()) {
            throw new IllegalArgumentException("Unexpected save layout");
        }
        byte[] patched = data.clone();
        byte[] guidBytes = inGuid.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(guidBytes, 0, patched, slotString.valueOffset(), guidBytes.length);

        Arrays.fill(patched, headerSlot, headerSlot + HEADER_CLASS_FIELD, (byte) 0);
        System.arraycopy(inClassBytes, 0, patched, headerSlot, inClassBytes.length);
        writeInt(patched, headerSlot + HEADER_LEVEL, incoming.field("Level").asInt());
        writeInt(patched, headerSlot + HEADER_GOLD, incoming.field("Gold").asInt());

        writeInt(patched, gameState.lengthOffset, newBson.length);
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length + newBson.length - gameState.dataLength);
        out.write(patched, 0, bsonStart);
        out.writeBytes(newBson);
        out.write(patched, bsonEnd, patched.length - bsonEnd);
        byte[] result = out.toByteArray();

        verify(data, layout, result, outIndex, inIndex, outGuid, inGuid);
        return result;
    }

    /* ======================================================================== */
    /* Parses the save and checks it is in the state a swap is verified for.    */
    /* ======================================================================== */
    private SaveLayout locate(byte[] data) {
        NrbfReader nrbf = NrbfReader.parse(data);
        ClassObject root = nrbf.root();
        if (!root.className.endsWith("FHSaveData")) {
            throw new IllegalArgumentException("Not a Frosthaven campaign save");
        }
        if (!(nrbf.resolve(root.member("FastReloadState")) instanceof Null)) {
            throw new IllegalArgumentException("A scenario is in progress. Party changes are only possible before entering it.");
        }
        if (!(nrbf.resolve(root.member("GameState")) instanceof ArrayObject gameState) || gameState.dataOffset < 0) {
            throw new IllegalArgumentException("Save has no campaign state");
        }
        if (BsonTree.storedLength(data, gameState.dataOffset) != gameState.dataLength) {
            throw new IllegalArgumentException("Campaign state lengths disagree");
        }
        Doc bson = BsonTree.decode(data, gameState.dataOffset);
        if (!Arrays.equals(BsonTree.encode(bson), 0, gameState.dataLength,
                data, gameState.dataOffset, gameState.dataOffset + gameState.dataLength)) {
            throw new IllegalArgumentException("Campaign state doesn't re-encode identically");
        }

        if (!bson.has("ActiveScenario") || bson.field("ActiveScenario").isNull()) {
            throw new IllegalArgumentException("No active scenario. Choose the party in game.");
        }
        Doc scenario = bson.field("ActiveScenario").doc();
        if (scenario.field("HasEnteredScenario").asBoolean()) {
            throw new IllegalArgumentException("The scenario has already been entered.");
        }
        List<Doc> settings = scenario.field("CharacterScenarioSettings").doc().documents();
        if (settings.isEmpty()) {
            throw new IllegalArgumentException("The active scenario has no party yet. Choose the party in game.");
        }
        int scenarioId = scenario.path("ScenarioID", "ID").asInt();
        List<Doc> characters = bson.field("AllCharacters").doc().documents();

        if (!(nrbf.resolve(root.member("SlotAssignments")) instanceof ArrayObject slots)) {
            throw new IllegalArgumentException("Save has no party slots");
        }
        List<Str> slotStrings = new ArrayList<>();
        for (Object item : slots.items) {
            Object value = nrbf.resolve(item);
            if (value instanceof Str s) {
                slotStrings.add(s);
            } else if (!(value instanceof Null)) {
                throw new IllegalArgumentException("Unexpected party slot entry");
            }
        }
        // Every scenario slot must be backed by a party slot, or the save isn't one we understand
        for (Doc setting : settings) {
            String guid = guidString(setting.path("CharacterID", "ID").asBinary());
            if (slotStrings.stream().noneMatch(s -> s.value().equals(guid))) {
                throw new IllegalArgumentException("Party slots don't match the active scenario");
            }
            indexOfCharacter(characters, setting.path("CharacterID", "ID").asBinary());
        }
        return new SaveLayout(nrbf, gameState, bson, characters, settings, slotStrings, scenarioId);
    }

    /* Re-parses the result and checks that exactly the intended change happened. */
    private void verify(byte[] before, SaveLayout old, byte[] after, int outIndex, int inIndex,
            String outGuid, String inGuid) {
        SaveLayout check = locate(after);
        int delta = after.length - before.length;
        if (check.nrbf.endOffset() != old.nrbf.endOffset() + delta
                || check.gameState.dataLength != old.gameState.dataLength + delta
                || check.characters.size() != old.characters.size()
                || check.settings.size() != old.settings.size()) {
            throw new IllegalArgumentException("Edited save failed verification");
        }
        byte[] inId = characterId(check.characters.get(inIndex));
        byte[] outId = characterId(check.characters.get(outIndex));
        boolean inPresent = false;
        for (Doc setting : check.settings) {
            byte[] id = setting.path("CharacterID", "ID").asBinary();
            if (Arrays.equals(id, outId)) {
                throw new IllegalArgumentException("Edited save failed verification");
            }
            inPresent |= Arrays.equals(id, inId);
        }
        boolean slotsOk = check.slotStrings.stream().anyMatch(s -> s.value().equals(inGuid))
                && check.slotStrings.stream().noneMatch(s -> s.value().equals(outGuid));
        if (!inPresent || !slotsOk) {
            throw new IllegalArgumentException("Edited save failed verification");
        }
    }

    /* ---------------------------------------------------------------- helpers */

    /* Offset of the header slot whose class text is exactly classId (NUL padded), or throw */
    private static int headerSlot(byte[] data, int headerEnd, String classId) {
        byte[] needle = classId.getBytes(StandardCharsets.US_ASCII);
        int found = -1;
        for (int i = 1; i + HEADER_CLASS_FIELD + 8 <= headerEnd; i++) {
            if (data[i - 1] != 0 || !Arrays.equals(data, i, i + needle.length, needle, 0, needle.length)) {
                continue;
            }
            boolean padded = true;
            for (int j = i + needle.length; j < i + HEADER_CLASS_FIELD; j++) {
                if (data[j] != 0) {
                    padded = false;
                    break;
                }
            }
            if (padded) {
                if (found >= 0) {
                    throw new IllegalArgumentException("Class appears twice in the save header");
                }
                found = i;
            }
        }
        if (found < 0) {
            throw new IllegalArgumentException("Party slot not found in the save header");
        }
        return found;
    }

    private static Member member(int index, Doc character) {
        return new Member(index, character.field("Name").asString().trim(), classId(character));
    }

    private static String classId(Doc character) {
        return character.path("ClassID", "ID").asString();
    }

    private static byte[] characterId(Doc character) {
        byte[] id = character.path("ID", "ID").asBinary();
        if (id.length != 16) {
            throw new IllegalArgumentException("Unexpected character ID");
        }
        return id;
    }

    // Characters waiting to retire keep a WeekRetired; retired ones move to RetiredCharacters
    private static boolean isAvailable(Doc character) {
        return !character.has("WeekRetired") || character.field("WeekRetired").asInt() == 0;
    }

    private static int indexOfCharacter(List<Doc> characters, byte[] id) {
        for (int i = 0; i < characters.size(); i++) {
            if (Arrays.equals(characterId(characters.get(i)), id)) {
                return i;
            }
        }
        throw new IllegalArgumentException("Scenario party member is missing from the campaign");
    }

    /* .NET Guid.ToString(): the first three groups are stored little-endian */
    static String guidString(byte[] b) {
        int[] order = {3, 2, 1, 0, -1, 5, 4, -1, 7, 6, -1, 8, 9, -1, 10, 11, 12, 13, 14, 15};
        StringBuilder sb = new StringBuilder(36);
        for (int i : order) {
            if (i < 0) {
                sb.append('-');
            } else {
                sb.append(String.format("%02x", b[i] & 0xff));
            }
        }
        return sb.toString();
    }

    private static void writeInt(byte[] data, int offset, int value) {
        data[offset] = (byte) value;
        data[offset + 1] = (byte) (value >>> 8);
        data[offset + 2] = (byte) (value >>> 16);
        data[offset + 3] = (byte) (value >>> 24);
    }
}
