package com.plum.se64;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java On-Device Papyrus {@code .pex} v3.2 Generator & Lossless Vanilla Extender
 * for SE64-SKSE64 ({@code se64-skse-core}).
 *
 * <p>ZERO {@code android.*} dependencies — testable directly under standard Linux JDK.
 * <ul>
 *   <li>Reuses {@link Se64HavokPackfile#extractFromBsa} to read vanilla {@code .pex} scripts from
 *       {@code <runDir>/Game/Data/Skyrim - Misc.bsa} on-device without bundling Bethesda assets.</li>
 *   <li>Losslessly extends the 6 vanilla scripts needing SKSE natives/events
 *       ({@code ActiveMagicEffect}, {@code Alias}, {@code Form}, {@code Game}, {@code Math},
 *       {@code Utility}) while keeping every original bytecode instruction, variable, property,
 *       debug entry, and string-table index intact.</li>
 *   <li>Emits 14 clean-room standalone {@code .pex} scripts ({@code SKSE}, {@code UI},
 *       {@code UICallback}, {@code ModEvent}, {@code StringUtil}, {@code Input}, {@code ConsoleUtil},
 *       {@code PapyrusUtil}, {@code StorageUtil}, {@code JsonUtil}, {@code MiscUtil},
 *       {@code MfgConsoleFunc}, {@code MfgConsoleFuncExt}, {@code ActorUtil}) matching
 *       {@code SE64_SKSE_FN_DESCS64} in {@code src/skse/se64_skse64.h} 1-to-1.</li>
 * </ul>
 */
public final class Se64SksePexGenerator {

    public static final String GENERATED_MOD_ID = "se64-skse-core";

    public static final int PEX_MAGIC   = 0xFA57C0DE;
    public static final int PEX_MAJOR   = 3;
    public static final int PEX_MINOR   = 2;
    public static final int PEX_GAME_ID = 1;

    private static final int FN_FLAG_GLOBAL = 0x01;
    private static final int FN_FLAG_NATIVE = 0x02;

    /** Fixed operand counts for Skyrim SE PEX v3.2 opcodes 0..35 (excluding vararg 23..25). */
    private static final int[] PEX_FIXED_OP_ARGS = {
            0, /* 00 NOP */
            3, /* 01 IADD */
            3, /* 02 FADD */
            3, /* 03 ISUB */
            3, /* 04 FSUB */
            3, /* 05 IMUL */
            3, /* 06 FMUL */
            3, /* 07 IDIV */
            3, /* 08 FDIV */
            3, /* 09 IMOD */
            2, /* 10 NOT */
            2, /* 11 INEG */
            2, /* 12 FNEG */
            2, /* 13 ASSIGN */
            2, /* 14 CAST */
            3, /* 15 CMP_EQ */
            3, /* 16 CMP_LT */
            3, /* 17 CMP_LTE */
            3, /* 18 CMP_GT */
            3, /* 19 CMP_GTE */
            1, /* 20 JMP */
            2, /* 21 JMPT */
            2, /* 22 JMPF */
            -1, /* 23 CALLMETHOD (3 fixed + varargs) */
            -1, /* 24 CALLPARENT (2 fixed + varargs) */
            -1, /* 25 CALLSTATIC (3 fixed + varargs) */
            1, /* 26 RETURN */
            3, /* 27 STRCAT */
            3, /* 28 PROPGET */
            3, /* 29 PROPSET */
            2, /* 30 ARRAY_CREATE */
            2, /* 31 ARRAY_LENGTH */
            3, /* 32 ARRAY_GETELEMENT */
            3, /* 33 ARRAY_SETELEMENT */
            4, /* 34 ARRAY_FINDELEMENT */
            4  /* 35 ARRAY_RFINDELEMENT */
    };

    private Se64SksePexGenerator() {}

    public interface ProgressCallback {
        void onProgress(int done, int total, String label);
    }

    public static final class ParamSpec {
        public final String name;
        public final String type;

        public ParamSpec(String name, String type) {
            this.name = name;
            this.type = type;
        }
    }

    public static final class FnSpec {
        public final String name;
        public final String retType;
        public final boolean isStatic;
        public final boolean isNative;
        public final List<ParamSpec> params;
        public final boolean emitZeroReturnStub;
        public final int stubIntValue;

        public FnSpec(String name, String retType, boolean isStatic, boolean isNative,
                      List<ParamSpec> params, boolean emitZeroReturnStub, int stubIntValue) {
            this.name = name;
            this.retType = retType;
            this.isStatic = isStatic;
            this.isNative = isNative;
            this.params = params == null ? Collections.<ParamSpec>emptyList() : params;
            this.emitZeroReturnStub = emitZeroReturnStub;
            this.stubIntValue = stubIntValue;
        }
    }

    public static final class GenerateResult {
        public int scriptsWritten;
        public int vanillaExtendedCount;
        public int skseGeneratedCount;
        public int nativeFunctionsDeclared;
        public boolean storageDirCreated;
        public Se64VortexCatalog.ManagedMod outputMod;
        public String error = "";
    }

    public static final class ParsedPexSummary {
        public int magic;
        public int majorVersion;
        public int minorVersion;
        public int gameId;
        public String objectName = "";
        public String parentClass = "";
        public final Map<String, Integer> fnFlagsByLower = new LinkedHashMap<>();
    }

    /* ==========================================================================================
     * Big-endian Cursor & Lossless PEX v3.2 Parser / Extender
     * ========================================================================================== */
    private static final class Cursor {
        final byte[] data;
        int pos;

        Cursor(byte[] data) {
            this.data = data;
        }

        int u8() throws IOException {
            if (pos >= data.length) throw new IOException("PEX EOF u8 @ " + pos);
            return data[pos++] & 0xFF;
        }

        int u16() throws IOException {
            if (pos + 2 > data.length) throw new IOException("PEX EOF u16 @ " + pos);
            int v = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
            pos += 2;
            return v;
        }

        long u32() throws IOException {
            if (pos + 4 > data.length) throw new IOException("PEX EOF u32 @ " + pos);
            long v = ((long) (data[pos] & 0xFF) << 24)
                    | ((long) (data[pos + 1] & 0xFF) << 16)
                    | ((long) (data[pos + 2] & 0xFF) << 8)
                    | ((long) (data[pos + 3] & 0xFF));
            pos += 4;
            return v;
        }

        void skip(int n) throws IOException {
            if (n < 0 || pos + n > data.length) throw new IOException("PEX EOF skip " + n + " @ " + pos);
            pos += n;
        }

        String pexString() throws IOException {
            int len = u16();
            if (pos + len > data.length) throw new IOException("PEX EOF string @ " + pos);
            String s = new String(data, pos, len, StandardCharsets.ISO_8859_1);
            pos += len;
            return s;
        }
    }

    private static final class ParsedState {
        int nameIdx;
        String name;
        int fnCount;
        byte[] fnsRaw;
        final Set<String> existingFnNamesLower = new HashSet<>();
    }

    public static ParsedPexSummary inspectPex(byte[] pex) throws IOException {
        if (pex == null || pex.length < 18) throw new IOException("PEX zu kurz");
        Cursor c = new Cursor(pex);
        ParsedPexSummary sum = new ParsedPexSummary();
        sum.magic = (int) c.u32();
        sum.majorVersion = c.u8();
        sum.minorVersion = c.u8();
        sum.gameId = c.u16();
        if (sum.magic != PEX_MAGIC) {
            throw new IOException("Ung\u00FCltiger PEX-Magic: 0x" + Integer.toHexString(sum.magic));
        }
        c.skip(8); /* compileTime */
        c.pexString(); /* sourceFileName */
        c.pexString(); /* userName */
        c.pexString(); /* machineName */

        int strCount = c.u16();
        List<String> strs = new ArrayList<>(strCount);
        for (int i = 0; i < strCount; i++) strs.add(c.pexString());

        int hasDbg = c.u8();
        if (hasDbg != 0) {
            c.skip(8); /* modTime */
            int dbgFnCnt = c.u16();
            for (int i = 0; i < dbgFnCnt; i++) {
                c.skip(7);
                int lineCnt = c.u16();
                c.skip(2 * lineCnt);
            }
        }

        int ufCnt = c.u16();
        c.skip(3 * ufCnt);

        int objCnt = c.u16();
        if (objCnt < 1) throw new IOException("PEX ohne Objekte");
        int objNameIdx = c.u16();
        sum.objectName = getStr(strs, objNameIdx);
        long objSize = c.u32();
        int objEnd = c.pos + (int) objSize - 4;
        if (objSize < 14 || objEnd > pex.length) throw new IOException("Ung\u00FCltige PEX-Objektgr\u00F6\u00DFe");
        sum.parentClass = getStr(strs, c.u16());
        c.u16(); /* docString */
        c.u32(); /* userFlags */
        c.u16(); /* autoState */

        int varCnt = c.u16();
        for (int i = 0; i < varCnt; i++) {
            c.skip(8); /* name(2), type(2), userFlags(4) */
            skipVariableData(c);
        }

        int propCnt = c.u16();
        for (int i = 0; i < propCnt; i++) {
            c.skip(10); /* name(2), type(2), doc(2), userFlags(4) */
            int pflags = c.u8();
            if ((pflags & 0x04) != 0) {
                c.skip(2); /* autoVarName */
            } else {
                if ((pflags & 0x01) != 0) skipFunctionInfo(c);
                if ((pflags & 0x02) != 0) skipFunctionInfo(c);
            }
        }

        int stateCnt = c.u16();
        for (int s = 0; s < stateCnt; s++) {
            c.u16(); /* stateName */
            int fnCnt = c.u16();
            for (int f = 0; f < fnCnt; f++) {
                String fnName = getStr(strs, c.u16());
                c.skip(8); /* retType(2), doc(2), userFlags(4) */
                int fflags = c.u8();
                c.pos -= 9;
                skipFunctionInfo(c);
                sum.fnFlagsByLower.put(fnName.toLowerCase(Locale.ROOT), fflags);
            }
        }
        if (c.pos != objEnd) {
            throw new IOException("PEX Parse-Drift: pos=" + c.pos + " objEnd=" + objEnd);
        }
        return sum;
    }

    private static String getStr(List<String> strs, int idx) throws IOException {
        if (idx < 0 || idx >= strs.size()) throw new IOException("Ung\u00FCltiger PEX-StringIndex " + idx);
        return strs.get(idx);
    }

    private static void skipVariableData(Cursor c) throws IOException {
        int type = c.u8();
        switch (type) {
            case 0: return;
            case 1:
            case 2: c.skip(2); return;
            case 3:
            case 4: c.skip(4); return;
            case 5: c.skip(1); return;
            default: throw new IOException("Unbekannter PEX VariableData-Typ: " + type + " @ " + (c.pos - 1));
        }
    }

    private static void skipFunctionInfo(Cursor c) throws IOException {
        c.skip(9); /* returnType(2), docString(2), userFlags(4), flags(1) */
        int paramCnt = c.u16();
        c.skip(4 * paramCnt);
        int localCnt = c.u16();
        c.skip(4 * localCnt);
        int instCnt = c.u16();
        for (int i = 0; i < instCnt; i++) {
            int op = c.u8();
            if (op < 0 || op >= PEX_FIXED_OP_ARGS.length) {
                throw new IOException("Unbekannter PEX Opcode " + op + " @ " + (c.pos - 1));
            }
            if (op == 23 || op == 24 || op == 25) {
                int fixed = (op == 24) ? 2 : 3;
                for (int a = 0; a < fixed; a++) skipVariableData(c);
                int vcType = c.u8();
                if (vcType != 3) throw new IOException("Erwarte int-VarargCount, erhalten " + vcType);
                int vc = (int) c.u32();
                if (vc < 0 || vc > 64) throw new IOException("Unplausibler VarargCount " + vc);
                for (int a = 0; a < vc; a++) skipVariableData(c);
            } else {
                int cnt = PEX_FIXED_OP_ARGS[op];
                for (int a = 0; a < cnt; a++) skipVariableData(c);
            }
        }
    }

    /**
     * Parses a vanilla {@code .pex} v3.2 byte array and losslessly appends {@code extraFns} to its
     * default ({@code ""}) state. Passing an empty list produces a byte-for-byte identical output.
     */
    public static byte[] extendPex(byte[] pex, List<FnSpec> extraFns) throws IOException {
        if (pex == null || pex.length < 18) throw new IOException("PEX zu kurz");
        Cursor c = new Cursor(pex);
        int magic = (int) c.u32();
        if (magic != PEX_MAGIC) throw new IOException("Ung\u00FCltiger PEX-Magic");
        c.skip(12); /* major, minor, gameId, compileTime */
        c.pexString();
        c.pexString();
        c.pexString();
        int prefixEnd = c.pos; /* right before uint16 stringCount */

        int strCount = c.u16();
        List<String> strs = new ArrayList<>(strCount);
        Map<String, Integer> exactStrMap = new HashMap<>(strCount * 2);
        for (int i = 0; i < strCount; i++) {
            String s = c.pexString();
            strs.add(s);
            if (!exactStrMap.containsKey(s)) exactStrMap.put(s, i);
        }

        int dbgAndFlagsStart = c.pos;
        int hasDbg = c.u8();
        if (hasDbg != 0) {
            c.skip(8);
            int dbgFnCnt = c.u16();
            for (int i = 0; i < dbgFnCnt; i++) {
                c.skip(7);
                int lc = c.u16();
                c.skip(2 * lc);
            }
        }
        int ufCnt = c.u16();
        c.skip(3 * ufCnt);
        int objCount = c.u16();
        if (objCount != 1) throw new IOException("Unterst\u00FCtze nur single-object PEX (count=" + objCount + ")");
        int dbgFlagsAndObjCountEnd = c.pos;

        int objNameIdx = c.u16();
        long objSize = c.u32();
        int objBodyStart = c.pos;
        int objEnd = objBodyStart + (int) objSize - 4;
        if (objSize < 14 || objEnd != pex.length) {
            throw new IOException("PEX Objekt-Framing unerwartet: objEnd=" + objEnd + " len=" + pex.length);
        }

        c.skip(10); /* parent, doc, uflags, autostate */
        int varCnt = c.u16();
        for (int i = 0; i < varCnt; i++) {
            c.skip(8);
            skipVariableData(c);
        }
        int propCnt = c.u16();
        for (int i = 0; i < propCnt; i++) {
            c.skip(10);
            int fl = c.u8();
            if ((fl & 0x04) != 0) {
                c.skip(2);
            } else {
                if ((fl & 0x01) != 0) skipFunctionInfo(c);
                if ((fl & 0x02) != 0) skipFunctionInfo(c);
            }
        }
        int varsAndPropsEnd = c.pos;

        int stateCnt = c.u16();
        List<ParsedState> states = new ArrayList<>(stateCnt);
        ParsedState defaultState = null;
        for (int s = 0; s < stateCnt; s++) {
            ParsedState st = new ParsedState();
            st.nameIdx = c.u16();
            st.name = getStr(strs, st.nameIdx);
            st.fnCount = c.u16();
            int fnsStart = c.pos;
            for (int f = 0; f < st.fnCount; f++) {
                String fnName = getStr(strs, c.u16());
                st.existingFnNamesLower.add(fnName.toLowerCase(Locale.ROOT));
                skipFunctionInfo(c);
            }
            st.fnsRaw = Arrays.copyOfRange(pex, fnsStart, c.pos);
            states.add(st);
            if (st.name.isEmpty() && defaultState == null) {
                defaultState = st;
            }
        }
        if (c.pos != objEnd) {
            throw new IOException("PEX States enden bei " + c.pos + " != " + objEnd);
        }

        if (extraFns == null || extraFns.isEmpty()) {
            return Arrays.copyOf(pex, pex.length);
        }

        /* Collect all functions not already present (case-insensitive) */
        List<FnSpec> toAdd = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (defaultState != null) {
            seen.addAll(defaultState.existingFnNamesLower);
        }
        for (FnSpec fs : extraFns) {
            String low = fs.name.toLowerCase(Locale.ROOT);
            if (!seen.contains(low)) {
                seen.add(low);
                toAdd.add(fs);
            }
        }
        if (toAdd.isEmpty()) {
            return Arrays.copyOf(pex, pex.length);
        }

        /* Append new strings to end of stringTable so all existing uint16 indices stay valid */
        if (defaultState == null) {
            defaultState = new ParsedState();
            defaultState.name = "";
            defaultState.nameIdx = internPexString(strs, exactStrMap, "");
            defaultState.fnCount = 0;
            defaultState.fnsRaw = new byte[0];
            states.add(defaultState);
        }

        ByteArrayOutputStream extraFnBuf = new ByteArrayOutputStream();
        DataOutputStream extraOut = new DataOutputStream(extraFnBuf);
        for (FnSpec fs : toAdd) {
            writeNamedFunction(extraOut, fs, strs, exactStrMap);
        }
        extraOut.flush();
        byte[] extraBytes = extraFnBuf.toByteArray();

        ByteArrayOutputStream objBody = new ByteArrayOutputStream();
        DataOutputStream bodyOut = new DataOutputStream(objBody);
        bodyOut.write(pex, objBodyStart, varsAndPropsEnd - objBodyStart);
        bodyOut.writeShort(states.size());
        for (ParsedState st : states) {
            bodyOut.writeShort(st.nameIdx);
            if (st == defaultState) {
                bodyOut.writeShort(st.fnCount + toAdd.size());
                bodyOut.write(st.fnsRaw);
                bodyOut.write(extraBytes);
            } else {
                bodyOut.writeShort(st.fnCount);
                bodyOut.write(st.fnsRaw);
            }
        }
        bodyOut.flush();
        byte[] newBodyBytes = objBody.toByteArray();

        ByteArrayOutputStream full = new ByteArrayOutputStream(pex.length + extraBytes.length + 512);
        DataOutputStream out = new DataOutputStream(full);
        out.write(pex, 0, prefixEnd);
        out.writeShort(strs.size());
        for (String s : strs) {
            byte[] sb = s.getBytes(StandardCharsets.ISO_8859_1);
            out.writeShort(sb.length);
            out.write(sb);
        }
        out.write(pex, dbgAndFlagsStart, dbgFlagsAndObjCountEnd - dbgAndFlagsStart);
        out.writeShort(objNameIdx);
        out.writeInt(4 + newBodyBytes.length);
        out.write(newBodyBytes);
        out.flush();
        return full.toByteArray();
    }

    private static String cleanRoomParentClass(String className) {
        if ("ColorForm".equals(className) || "Debris".equals(className)
                || "FootstepSet".equals(className) || "LightingTemplate".equals(className)
                || "MaterialObject".equals(className)) {
            return "Form";
        }
        return "";
    }

    /** Builds a clean-room SKSE64 / plugin {@code .pex} v3.2 file without external sources. */
    public static byte[] buildCleanRoomPex(String className, List<FnSpec> fns) throws IOException {
        List<String> strs = new ArrayList<>();
        Map<String, Integer> map = new HashMap<>();

        String parentClass = cleanRoomParentClass(className);
        int emptyIdx = internPexString(strs, map, "");
        int hiddenIdx = internPexString(strs, map, "hidden");
        int clsIdx = internPexString(strs, map, className);
        int parentIdx = parentClass.isEmpty() ? emptyIdx : internPexString(strs, map, parentClass);

        ByteArrayOutputStream fnBuf = new ByteArrayOutputStream();
        DataOutputStream fnOut = new DataOutputStream(fnBuf);
        for (FnSpec fs : fns) {
            writeNamedFunction(fnOut, fs, strs, map);
        }
        fnOut.flush();
        byte[] fnBytes = fnBuf.toByteArray();

        ByteArrayOutputStream objBody = new ByteArrayOutputStream();
        DataOutputStream bOut = new DataOutputStream(objBody);
        bOut.writeShort(parentIdx); /* parentClassName */
        bOut.writeShort(emptyIdx); /* docString = "" */
        bOut.writeInt(1);          /* userFlags = Hidden (bit 0) */
        bOut.writeShort(emptyIdx); /* autoStateName = "" */
        bOut.writeShort(0);        /* numVariables = 0 */
        bOut.writeShort(0);        /* numProperties = 0 */
        bOut.writeShort(1);        /* numStates = 1 */
        bOut.writeShort(emptyIdx); /* stateName = "" */
        bOut.writeShort(fns.size());
        bOut.write(fnBytes);
        bOut.flush();
        byte[] bodyBytes = objBody.toByteArray();

        ByteArrayOutputStream full = new ByteArrayOutputStream(512 + bodyBytes.length);
        DataOutputStream out = new DataOutputStream(full);
        out.writeInt(PEX_MAGIC);
        out.writeByte(PEX_MAJOR);
        out.writeByte(PEX_MINOR);
        out.writeShort(PEX_GAME_ID);
        out.writeLong(1700000000L);
        writePexString(out, className + ".psc");
        writePexString(out, "SE64");
        writePexString(out, "SE64-ARM64");
        out.writeShort(strs.size());
        for (String s : strs) {
            writePexString(out, s);
        }
        out.writeByte(0); /* hasDebugInfo = 0 */
        out.writeShort(1); /* userFlagsCount = 1 */
        out.writeShort(hiddenIdx);
        out.writeByte(0);
        out.writeShort(1); /* objectCount = 1 */
        out.writeShort(clsIdx);
        out.writeInt(4 + bodyBytes.length);
        out.write(bodyBytes);
        out.flush();
        return full.toByteArray();
    }

    private static int internPexString(List<String> strs, Map<String, Integer> map, String s) throws IOException {
        Integer existing = map.get(s);
        if (existing != null) return existing;
        int idx = strs.size();
        if (idx >= 0xFFFF) throw new IOException("PEX StringTable \u00DCberlauf");
        strs.add(s);
        map.put(s, idx);
        return idx;
    }

    private static void writePexString(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.ISO_8859_1);
        out.writeShort(b.length);
        out.write(b);
    }

    private static void writeNamedFunction(
            DataOutputStream out, FnSpec fs, List<String> strs, Map<String, Integer> map
    ) throws IOException {
        int nameIdx = internPexString(strs, map, fs.name);
        int retIdx = internPexString(strs, map, fs.retType);
        int docIdx = internPexString(strs, map, "");
        int flags = (fs.isStatic ? FN_FLAG_GLOBAL : 0) | (fs.isNative ? FN_FLAG_NATIVE : 0);

        out.writeShort(nameIdx);
        out.writeShort(retIdx);
        out.writeShort(docIdx);
        out.writeInt(0); /* userFlags */
        out.writeByte(flags);
        out.writeShort(fs.params.size());
        for (ParamSpec ps : fs.params) {
            out.writeShort(internPexString(strs, map, ps.name));
            out.writeShort(internPexString(strs, map, ps.type));
        }
        out.writeShort(0); /* localCount */
        if (fs.emitZeroReturnStub) {
            out.writeShort(1); /* 1 instruction: RETURN int(stubIntValue) */
            out.writeByte(26); /* RETURN */
            out.writeByte(3);  /* VariableData type = Int */
            out.writeInt(fs.stubIntValue);
        } else {
            out.writeShort(0); /* instCount = 0 (native or empty event handler) */
        }
    }

    /* ==========================================================================================
     * Exact SKSE64 & Plugin Papyrus Signature Registry (matches SE64_SKSE_FN_DESCS64 1-to-1)
     * ========================================================================================== */
    private static List<ParamSpec> params(String... nameTypePairs) {
        List<ParamSpec> list = new ArrayList<>(nameTypePairs.length / 2);
        for (int i = 0; i + 1 < nameTypePairs.length; i += 2) {
            list.add(new ParamSpec(nameTypePairs[i], nameTypePairs[i + 1]));
        }
        return list;
    }

    private static FnSpec nat(String name, String ret, boolean isStatic, String... paramPairs) {
        return new FnSpec(name, ret, isStatic, true, params(paramPairs), false, 0);
    }

    private static FnSpec evt(String name, String... paramPairs) {
        return new FnSpec(name, "None", false, false, params(paramPairs), false, 0);
    }

    private static FnSpec stubInt(String name, int value, String... paramPairs) {
        return new FnSpec(name, "Int", true, false, params(paramPairs), true, value);
    }

    private static List<FnSpec> commonEventStubs() {
        return Arrays.asList(
                evt("OnMenuOpen", "menuName", "String"),
                evt("OnMenuClose", "menuName", "String"),
                evt("OnKeyDown", "keyCode", "Int"),
                evt("OnKeyUp", "keyCode", "Int", "holdTime", "Float"),
                evt("OnControlDown", "control", "String"),
                evt("OnControlUp", "control", "String", "holdTime", "Float")
        );
    }

    /** The 11 vanilla BSA scripts that SKSE64 extends with new native functions/events. */
    public static Map<String, List<FnSpec>> vanillaExtensionSpecs() {
        Map<String, List<FnSpec>> m = new LinkedHashMap<>();

        List<FnSpec> ame = new ArrayList<>(Arrays.asList(
                nat("RegisterForMenu", "None", false, "menuName", "String"),
                nat("UnregisterForAllMenus", "None", false),
                nat("RegisterForModEvent", "None", false, "eventName", "String", "callbackName", "String"),
                nat("RegisterForKey", "None", false, "keyCode", "Int")
        ));
        ame.addAll(commonEventStubs());
        m.put("ActiveMagicEffect", ame);

        List<FnSpec> alias = new ArrayList<>(Arrays.asList(
                nat("RegisterForMenu", "None", false, "menuName", "String"),
                nat("UnregisterForAllMenus", "None", false),
                nat("RegisterForModEvent", "None", false, "eventName", "String", "callbackName", "String"),
                nat("RegisterForKey", "None", false, "keyCode", "Int")
        ));
        alias.addAll(commonEventStubs());
        m.put("Alias", alias);

        List<FnSpec> form = new ArrayList<>(Arrays.asList(
                nat("RegisterForMenu", "None", false, "menuName", "String"),
                nat("UnregisterForMenu", "None", false, "menuName", "String"),
                nat("UnregisterForAllMenus", "None", false),
                nat("RegisterForModEvent", "None", false, "eventName", "String", "callbackName", "String"),
                nat("UnregisterForModEvent", "None", false, "eventName", "String"),
                nat("UnregisterForAllModEvents", "None", false),
                nat("RegisterForKey", "None", false, "keyCode", "Int"),
                nat("UnregisterForKey", "None", false, "keyCode", "Int"),
                nat("UnregisterForAllKeys", "None", false),
                nat("RegisterForControl", "None", false, "control", "String"),
                nat("UnregisterForControl", "None", false, "control", "String"),
                nat("UnregisterForAllControls", "None", false),
                nat("SendModEvent", "None", false, "eventName", "String", "strArg", "String", "numArg", "Float"),
                nat("GetName", "String", false),
                nat("GetWeight", "Float", false),
                nat("GetType", "Int", false),
                nat("HasKeywordString", "Bool", false, "asKeyword", "String"),
                nat("IsPlayable", "Bool", false)
        ));
        form.addAll(commonEventStubs());
        m.put("Form", form);

        m.put("Game", Arrays.asList(
                nat("GetModCount", "Int", true),
                nat("GetModByName", "Int", true, "name", "String"),
                nat("GetModName", "String", true, "modIndex", "Int"),
                nat("GetLightModCount", "Int", true),
                nat("GetLightModName", "String", true, "index", "Int"),
                nat("GetFormEx", "Form", true, "formId", "Int"),
                nat("SetGameSettingFloat", "None", true, "setting", "String", "value", "Float"),
                nat("SetGameSettingInt", "None", true, "setting", "String", "value", "Int"),
                nat("SetGameSettingBool", "None", true, "setting", "String", "value", "Bool"),
                nat("SetGameSettingString", "None", true, "setting", "String", "value", "String"),
                nat("IsPluginInstalled", "Bool", true, "name", "String"),
                nat("GetCameraState", "Int", true),
                nat("GetCurrentConsoleRef", "ObjectReference", true),
                nat("GetCurrentCrosshairRef", "ObjectReference", true)
        ));

        m.put("Weapon", Arrays.asList(
                nat("GetWeaponType", "Int", false),
                nat("GetBaseDamage", "Int", false),
                nat("GetSpeed", "Float", false),
                nat("GetReach", "Float", false),
                nat("GetStagger", "Float", false)
        ));

        m.put("Armor", Arrays.asList(
                nat("GetArmorRating", "Int", false),
                nat("GetSlotMask", "Int", false),
                nat("IsHeavyArmor", "Bool", false),
                nat("IsLightArmor", "Bool", false),
                nat("IsClothing", "Bool", false),
                nat("IsShield", "Bool", false)
        ));

        m.put("Actor", Arrays.asList(
                nat("GetEquippedObject", "Form", false, "location", "Int"),
                nat("GetWornForm", "Form", false, "slotMask", "Int"),
                nat("QueueNiNodeUpdate", "None", false),
                nat("ChangeHeadPart", "None", false, "hPart", "HeadPart"),
                nat("IsAIEnabled", "Bool", false),
                nat("IsSwimming", "Bool", false),
                nat("SetExpressionPhoneme", "None", false, "index", "Int", "value", "Float")
        ));

        m.put("MagicEffect", Arrays.asList(
                nat("IsEffectFlagSet", "Bool", false, "flag", "Int"),
                nat("GetSkillLevel", "Int", false),
                nat("GetProjectile", "Projectile", false),
                nat("GetCastingType", "Int", false),
                nat("GetDeliveryType", "Int", false),
                nat("GetArea", "Int", false),
                nat("GetResistance", "String", false)
        ));

        m.put("ObjectReference", Arrays.asList(
                nat("GetDisplayName", "String", false),
                nat("SetDisplayName", "Bool", false, "value", "String", "force", "Bool"),
                nat("GetNumItems", "Int", false)
        ));

        m.put("Utility", Arrays.asList(
                nat("CreateStringArray", "String[]", true, "size", "Int", "fill", "String"),
                nat("CreateIntArray", "Int[]", true, "size", "Int", "fill", "Int"),
                nat("CreateFloatArray", "Float[]", true, "size", "Int", "fill", "Float"),
                nat("CreateBoolArray", "Bool[]", true, "size", "Int", "fill", "Bool"),
                nat("CreateFormArray", "Form[]", true, "size", "Int", "fill", "Form"),
                nat("ResizeIntArray", "Int[]", true, "source", "Int[]", "size", "Int", "fill", "Int"),
                nat("ResizeFloatArray", "Float[]", true, "source", "Float[]", "size", "Int", "fill", "Float"),
                nat("ResizeStringArray", "String[]", true, "source", "String[]", "size", "Int", "fill", "String"),
                nat("ResizeFormArray", "Form[]", true, "source", "Form[]", "size", "Int", "fill", "Form"),
                nat("CreateAliasArray", "Alias[]", true, "size", "Int", "fill", "Alias"),
                nat("ResizeAliasArray", "Alias[]", true, "source", "Alias[]", "size", "Int", "fill", "Alias"),
                nat("GetINIInt", "Int", true, "ini", "String"),
                nat("GetINIFloat", "Float", true, "ini", "String"),
                nat("GetINIBool", "Bool", true, "ini", "String"),
                nat("GetINIString", "String", true, "ini", "String")
        ));

        m.put("Math", Arrays.asList(
                nat("LogicalAnd", "Int", true, "arg1", "Int", "arg2", "Int"),
                nat("LogicalOr", "Int", true, "arg1", "Int", "arg2", "Int"),
                nat("LogicalXor", "Int", true, "arg1", "Int", "arg2", "Int"),
                nat("LogicalNot", "Int", true, "arg1", "Int"),
                nat("LeftShift", "Int", true, "value", "Int", "shiftBy", "Int"),
                nat("RightShift", "Int", true, "value", "Int", "shiftBy", "Int")
        ));

        return m;
    }

    /** The 40 clean-room SKSE64 & plugin {@code .pex} scripts generated directly on device. */
    public static Map<String, List<FnSpec>> standaloneSkseSpecs() {
        Map<String, List<FnSpec>> m = new LinkedHashMap<>();

        m.put("SKSE", Arrays.asList(
                nat("GetVersion", "Int", true),
                nat("GetVersionMinor", "Int", true),
                nat("GetVersionBeta", "Int", true),
                nat("GetVersionRelease", "Int", true),
                stubInt("GetScriptVersionRelease", 72),
                nat("GetPluginVersion", "Int", true, "name", "String")
        ));

        m.put("UI", Arrays.asList(
                nat("SetBool", "None", true, "menuName", "String", "target", "String", "value", "Bool"),
                nat("SetInt", "None", true, "menuName", "String", "target", "String", "value", "Int"),
                nat("SetFloat", "None", true, "menuName", "String", "target", "String", "value", "Float"),
                nat("SetString", "None", true, "menuName", "String", "target", "String", "value", "String"),
                nat("GetBool", "Bool", true, "menuName", "String", "target", "String"),
                nat("GetInt", "Int", true, "menuName", "String", "target", "String"),
                nat("GetFloat", "Float", true, "menuName", "String", "target", "String"),
                nat("GetString", "String", true, "menuName", "String", "target", "String"),
                nat("Invoke", "None", true, "menuName", "String", "target", "String"),
                nat("InvokeBool", "None", true, "menuName", "String", "target", "String", "arg", "Bool"),
                nat("InvokeInt", "None", true, "menuName", "String", "target", "String", "arg", "Int"),
                nat("InvokeFloat", "None", true, "menuName", "String", "target", "String", "arg", "Float"),
                nat("InvokeString", "None", true, "menuName", "String", "target", "String", "arg", "String"),
                nat("InvokeBoolA", "None", true, "menuName", "String", "target", "String", "args", "Bool[]"),
                nat("InvokeIntA", "None", true, "menuName", "String", "target", "String", "args", "Int[]"),
                nat("InvokeFloatA", "None", true, "menuName", "String", "target", "String", "args", "Float[]"),
                nat("InvokeStringA", "None", true, "menuName", "String", "target", "String", "args", "String[]"),
                nat("IsMenuOpen", "Bool", true, "menuName", "String"),
                nat("IsTextInputEnabled", "Bool", true),
                nat("OpenCustomMenu", "None", true, "swfPath", "String", "flags", "Int"),
                nat("CloseCustomMenu", "None", true)
        ));

        m.put("UICallback", Arrays.asList(
                nat("Create", "Int", true, "menuName", "String", "target", "String"),
                nat("Send", "Bool", true, "handle", "Int"),
                nat("Release", "None", true, "handle", "Int"),
                nat("PushBool", "None", true, "handle", "Int", "value", "Bool"),
                nat("PushInt", "None", true, "handle", "Int", "value", "Int"),
                nat("PushFloat", "None", true, "handle", "Int", "value", "Float"),
                nat("PushString", "None", true, "handle", "Int", "value", "String"),
                nat("PushBoolA", "None", true, "handle", "Int", "args", "Bool[]"),
                nat("PushIntA", "None", true, "handle", "Int", "args", "Int[]"),
                nat("PushFloatA", "None", true, "handle", "Int", "args", "Float[]"),
                nat("PushStringA", "None", true, "handle", "Int", "args", "String[]")
        ));

        m.put("ModEvent", Arrays.asList(
                nat("Create", "Int", true, "eventName", "String"),
                nat("Send", "Bool", true, "handle", "Int"),
                nat("Release", "None", true, "handle", "Int"),
                nat("PushBool", "None", true, "handle", "Int", "value", "Bool"),
                nat("PushInt", "None", true, "handle", "Int", "value", "Int"),
                nat("PushFloat", "None", true, "handle", "Int", "value", "Float"),
                nat("PushString", "None", true, "handle", "Int", "value", "String"),
                nat("PushForm", "None", true, "handle", "Int", "value", "Form")
        ));

        m.put("StringUtil", Arrays.asList(
                nat("GetLength", "Int", true, "s", "String"),
                nat("GetNthChar", "String", true, "s", "String", "index", "Int"),
                nat("IsLetter", "Bool", true, "c", "String"),
                nat("IsDigit", "Bool", true, "c", "String"),
                nat("IsPunctuation", "Bool", true, "c", "String"),
                nat("IsPrintable", "Bool", true, "c", "String"),
                nat("Find", "Int", true, "s", "String", "toFind", "String", "startIndex", "Int"),
                nat("Substring", "String", true, "s", "String", "startIndex", "Int", "len", "Int"),
                nat("AsOrd", "Int", true, "c", "String"),
                nat("AsChar", "String", true, "c", "Int"),
                nat("Split", "String[]", true, "s", "String", "delimiter", "String")
        ));

        m.put("Input", Arrays.asList(
                nat("IsKeyPressed", "Bool", true, "dxKeycode", "Int"),
                nat("TapKey", "None", true, "dxKeycode", "Int"),
                nat("HoldKey", "None", true, "dxKeycode", "Int"),
                nat("ReleaseKey", "None", true, "dxKeycode", "Int"),
                nat("GetNumKeysPressed", "Int", true),
                nat("GetNthKeyPressed", "Int", true, "n", "Int"),
                nat("GetMappedKey", "Int", true, "control", "String", "deviceType", "Int"),
                nat("GetMappedControl", "String", true, "keycode", "Int")
        ));

        m.put("ConsoleUtil", Arrays.asList(
                nat("GetVersion", "Int", true),
                nat("ExecuteCommand", "None", true, "a_command", "String"),
                nat("GetSelectedReference", "ObjectReference", true),
                nat("SetSelectedReference", "None", true, "a_reference", "ObjectReference"),
                nat("PrintMessage", "None", true, "a_message", "String"),
                nat("ReadMessage", "String", true)
        ));

        m.put("PapyrusUtil", Arrays.asList(
                nat("GetVersion", "Int", true),
                nat("GetScriptVersion", "Int", true),
                nat("ResizeIntArray", "Int[]", true, "ArrayValues", "Int[]", "toSize", "Int", "filler", "Int"),
                nat("ResizeFloatArray", "Float[]", true, "ArrayValues", "Float[]", "toSize", "Int", "filler", "Float"),
                nat("ResizeStringArray", "String[]", true, "ArrayValues", "String[]", "toSize", "Int", "filler", "String"),
                nat("PushString", "String[]", true, "ArrayValues", "String[]", "push", "String"),
                nat("StringJoin", "String", true, "values", "String[]", "delimiter", "String"),
                nat("StringSplit", "String[]", true, "arg", "String", "delimiter", "String")
        ));

        m.put("StorageUtil", Arrays.asList(
                nat("SetIntValue", "Int", true, "ObjKey", "Form", "KeyName", "String", "value", "Int"),
                nat("GetIntValue", "Int", true, "ObjKey", "Form", "KeyName", "String", "missing", "Int"),
                nat("AdjustIntValue", "Int", true, "ObjKey", "Form", "KeyName", "String", "amount", "Int"),
                nat("UnsetIntValue", "Bool", true, "ObjKey", "Form", "KeyName", "String"),
                nat("HasIntValue", "Bool", true, "ObjKey", "Form", "KeyName", "String"),
                nat("SetFloatValue", "Float", true, "ObjKey", "Form", "KeyName", "String", "value", "Float"),
                nat("GetFloatValue", "Float", true, "ObjKey", "Form", "KeyName", "String", "missing", "Float"),
                nat("UnsetFloatValue", "Bool", true, "ObjKey", "Form", "KeyName", "String"),
                nat("HasFloatValue", "Bool", true, "ObjKey", "Form", "KeyName", "String"),
                nat("SetStringValue", "String", true, "ObjKey", "Form", "KeyName", "String", "value", "String"),
                nat("GetStringValue", "String", true, "ObjKey", "Form", "KeyName", "String", "missing", "String"),
                nat("UnsetStringValue", "Bool", true, "ObjKey", "Form", "KeyName", "String"),
                nat("HasStringValue", "Bool", true, "ObjKey", "Form", "KeyName", "String"),
                nat("SetFormValue", "Form", true, "ObjKey", "Form", "KeyName", "String", "value", "Form"),
                nat("GetFormValue", "Form", true, "ObjKey", "Form", "KeyName", "String", "missing", "Form"),
                nat("UnsetFormValue", "Bool", true, "ObjKey", "Form", "KeyName", "String"),
                nat("HasFormValue", "Bool", true, "ObjKey", "Form", "KeyName", "String"),
                nat("IntListAdd", "Int", true, "ObjKey", "Form", "KeyName", "String", "value", "Int", "allowDuplicate", "Bool"),
                nat("IntListGet", "Int", true, "ObjKey", "Form", "KeyName", "String", "index", "Int"),
                nat("IntListCount", "Int", true, "ObjKey", "Form", "KeyName", "String"),
                nat("IntListFind", "Int", true, "ObjKey", "Form", "KeyName", "String", "value", "Int"),
                nat("IntListClear", "Int", true, "ObjKey", "Form", "KeyName", "String"),
                nat("FloatListAdd", "Int", true, "ObjKey", "Form", "KeyName", "String", "value", "Float", "allowDuplicate", "Bool"),
                nat("FloatListGet", "Float", true, "ObjKey", "Form", "KeyName", "String", "index", "Int"),
                nat("FloatListCount", "Int", true, "ObjKey", "Form", "KeyName", "String"),
                nat("FloatListClear", "Int", true, "ObjKey", "Form", "KeyName", "String"),
                nat("StringListAdd", "Int", true, "ObjKey", "Form", "KeyName", "String", "value", "String", "allowDuplicate", "Bool"),
                nat("StringListGet", "String", true, "ObjKey", "Form", "KeyName", "String", "index", "Int"),
                nat("StringListCount", "Int", true, "ObjKey", "Form", "KeyName", "String"),
                nat("StringListClear", "Int", true, "ObjKey", "Form", "KeyName", "String"),
                nat("FormListAdd", "Int", true, "ObjKey", "Form", "KeyName", "String", "value", "Form", "allowDuplicate", "Bool"),
                nat("FormListCount", "Int", true, "ObjKey", "Form", "KeyName", "String"),
                nat("FormListClear", "Int", true, "ObjKey", "Form", "KeyName", "String")
        ));

        m.put("JsonUtil", Arrays.asList(
                nat("Load", "Bool", true, "FileName", "String"),
                nat("Save", "Bool", true, "FileName", "String", "minify", "Bool"),
                nat("JsonExists", "Bool", true, "FileName", "String"),
                nat("IsGood", "Bool", true, "FileName", "String"),
                nat("SetIntValue", "Int", true, "FileName", "String", "Path", "String", "value", "Int"),
                nat("GetIntValue", "Int", true, "FileName", "String", "Path", "String", "missing", "Int"),
                nat("UnsetIntValue", "Bool", true, "FileName", "String", "Path", "String"),
                nat("HasIntValue", "Bool", true, "FileName", "String", "Path", "String"),
                nat("SetFloatValue", "Float", true, "FileName", "String", "Path", "String", "value", "Float"),
                nat("GetFloatValue", "Float", true, "FileName", "String", "Path", "String", "missing", "Float"),
                nat("SetStringValue", "String", true, "FileName", "String", "Path", "String", "value", "String"),
                nat("GetStringValue", "String", true, "FileName", "String", "Path", "String", "missing", "String"),
                nat("SetFormValue", "Form", true, "FileName", "String", "Path", "String", "value", "Form"),
                nat("GetFormValue", "Form", true, "FileName", "String", "Path", "String", "missing", "Form"),
                nat("StringListAdd", "Int", true, "FileName", "String", "Path", "String", "value", "String", "allowDuplicate", "Bool"),
                nat("StringListGet", "String", true, "FileName", "String", "Path", "String", "index", "Int"),
                nat("StringListCount", "Int", true, "FileName", "String", "Path", "String"),
                nat("StringListClear", "Int", true, "FileName", "String", "Path", "String")
        ));

        m.put("MiscUtil", Arrays.asList(
                nat("ReadFromFile", "String", true, "FileName", "String"),
                nat("WriteToFile", "Bool", true, "FileName", "String", "contents", "String", "append", "Bool", "timestamp", "Bool"),
                nat("FileExists", "Bool", true, "FileName", "String"),
                nat("PrintConsole", "None", true, "text", "String")
        ));

        m.put("MfgConsoleFunc", Arrays.asList(
                nat("SetPhonemeModifier", "Bool", true, "akActor", "Actor", "mode", "Int", "id", "Int", "value", "Int"),
                nat("GetPhonemeModifier", "Int", true, "akActor", "Actor", "mode", "Int", "id", "Int"),
                nat("Reset", "None", true, "akActor", "Actor")
        ));

        /* Clean-room pure-Papyrus global helper scripts */
        m.put("MfgConsoleFuncExt", Collections.singletonList(
                stubInt("GetVersion", 1)
        ));

        m.put("ActorUtil", Arrays.asList(
                stubInt("CountPackageOverride", 0, "ActorRef", "Actor"),
                stubInt("RemoveAllPackageOverride", 0, "ActorRef", "Actor")
        ));

        /* JContainers SE v4.3.2 (API 4): 11 standalone scripts, 269 native functions */
        m.put("JContainers", Arrays.asList(
                nat("APIVersion", "Int", true),
                nat("featureVersion", "Int", true),
                nat("minorVersion", "Int", true),
                nat("patchVersion", "Int", true),
                nat("versionInt", "Int", true),
                nat("versionString", "String", true),
                nat("versionAtLeast", "Bool", true, "api", "Int", "feature", "Int", "minor", "Int", "patch", "Int"),
                nat("__isInstalled", "Bool", true),
                nat("userDirectory", "String", true),
                nat("fileExistsAtPath", "Bool", true, "path", "String"),
                nat("removeFileAtPath", "None", true, "path", "String"),
                nat("contentsOfDirectoryAtPath", "String[]", true, "directoryPath", "String", "extension", "String")
        ));

        m.put("JValue", Arrays.asList(
                nat("retain", "Int", true, "object", "Int", "tag", "String"),
                nat("release", "Int", true, "object", "Int"),
                nat("releaseAndRetain", "Int", true, "previousObject", "Int", "newObject", "Int", "tag", "String"),
                nat("zeroLifetime", "Int", true, "object", "Int"),
                nat("releaseObjectsWithTag", "None", true, "tag", "String"),
                nat("addToPool", "Int", true, "object", "Int", "poolName", "String"),
                nat("cleanPool", "None", true, "poolName", "String"),
                nat("shallowCopy", "Int", true, "object", "Int"),
                nat("deepCopy", "Int", true, "object", "Int"),
                nat("isExists", "Bool", true, "object", "Int"),
                nat("isArray", "Bool", true, "object", "Int"),
                nat("isMap", "Bool", true, "object", "Int"),
                nat("isIntegerMap", "Bool", true, "object", "Int"),
                nat("isFormMap", "Bool", true, "object", "Int"),
                nat("empty", "Bool", true, "object", "Int"),
                nat("count", "Int", true, "object", "Int"),
                nat("clear", "None", true, "object", "Int"),
                nat("readFromFile", "Int", true, "filePath", "String"),
                nat("readFromDirectory", "Int", true, "directoryPath", "String", "extension", "String"),
                nat("writeToFile", "None", true, "object", "Int", "filePath", "String"),
                nat("objectFromPrototype", "Int", true, "prototype", "String"),
                nat("toJsonString", "String", true, "object", "Int"),
                nat("solvedValueType", "Int", true, "object", "Int", "path", "String"),
                nat("hasPath", "Bool", true, "object", "Int", "path", "String"),
                nat("solveFlt", "Float", true, "object", "Int", "path", "String", "default", "Float"),
                nat("solveInt", "Int", true, "object", "Int", "path", "String", "default", "Int"),
                nat("solveStr", "String", true, "object", "Int", "path", "String", "default", "String"),
                nat("solveObj", "Int", true, "object", "Int", "path", "String", "default", "Int"),
                nat("solveForm", "Form", true, "object", "Int", "path", "String", "default", "Form"),
                nat("solveFltSetter", "Bool", true, "object", "Int", "path", "String", "value", "Float", "createMissingKeys", "Bool"),
                nat("solveIntSetter", "Bool", true, "object", "Int", "path", "String", "value", "Int", "createMissingKeys", "Bool"),
                nat("solveStrSetter", "Bool", true, "object", "Int", "path", "String", "value", "String", "createMissingKeys", "Bool"),
                nat("solveObjSetter", "Bool", true, "object", "Int", "path", "String", "value", "Int", "createMissingKeys", "Bool"),
                nat("solveFormSetter", "Bool", true, "object", "Int", "path", "String", "value", "Form", "createMissingKeys", "Bool"),
                nat("evalLuaFlt", "Float", true, "object", "Int", "luaCode", "String", "default", "Float"),
                nat("evalLuaInt", "Int", true, "object", "Int", "luaCode", "String", "default", "Int"),
                nat("evalLuaStr", "String", true, "object", "Int", "luaCode", "String", "default", "String"),
                nat("evalLuaObj", "Int", true, "object", "Int", "luaCode", "String", "default", "Int"),
                nat("evalLuaForm", "Form", true, "object", "Int", "luaCode", "String", "default", "Form"),
                nat("enableAPILog", "None", true, "arg0", "Bool")
        ));

        m.put("JMap", Arrays.asList(
                nat("object", "Int", true),
                nat("getInt", "Int", true, "object", "Int", "key", "String", "default", "Int"),
                nat("getFlt", "Float", true, "object", "Int", "key", "String", "default", "Float"),
                nat("getStr", "String", true, "object", "Int", "key", "String", "default", "String"),
                nat("getObj", "Int", true, "object", "Int", "key", "String", "default", "Int"),
                nat("getForm", "Form", true, "object", "Int", "key", "String", "default", "Form"),
                nat("setInt", "None", true, "object", "Int", "key", "String", "value", "Int"),
                nat("setFlt", "None", true, "object", "Int", "key", "String", "value", "Float"),
                nat("setStr", "None", true, "object", "Int", "key", "String", "value", "String"),
                nat("setObj", "None", true, "object", "Int", "key", "String", "container", "Int"),
                nat("setForm", "None", true, "object", "Int", "key", "String", "value", "Form"),
                nat("insertInt", "Int", true, "object", "Int", "key", "String", "value", "Int"),
                nat("insertFlt", "Float", true, "object", "Int", "key", "String", "value", "Float"),
                nat("insertStr", "String", true, "object", "Int", "key", "String", "value", "String"),
                nat("insertObj", "Int", true, "object", "Int", "key", "String", "container", "Int"),
                nat("insertForm", "Form", true, "object", "Int", "key", "String", "value", "Form"),
                nat("hasKey", "Bool", true, "object", "Int", "key", "String"),
                nat("valueType", "Int", true, "object", "Int", "key", "String"),
                nat("allKeys", "Int", true, "object", "Int"),
                nat("allKeysPArray", "String[]", true, "object", "Int"),
                nat("allValues", "Int", true, "object", "Int"),
                nat("removeKey", "Bool", true, "object", "Int", "key", "String"),
                nat("count", "Int", true, "object", "Int"),
                nat("clear", "None", true, "object", "Int"),
                nat("addPairs", "None", true, "object", "Int", "source", "Int", "overrideDuplicates", "Bool"),
                nat("nextKey", "String", true, "object", "Int", "previousKey", "String", "endKey", "String"),
                nat("getNthKey", "String", true, "object", "Int", "keyIndex", "Int")
        ));

        m.put("JIntMap", Arrays.asList(
                nat("object", "Int", true),
                nat("getInt", "Int", true, "object", "Int", "key", "Int", "default", "Int"),
                nat("getFlt", "Float", true, "object", "Int", "key", "Int", "default", "Float"),
                nat("getStr", "String", true, "object", "Int", "key", "Int", "default", "String"),
                nat("getObj", "Int", true, "object", "Int", "key", "Int", "default", "Int"),
                nat("getForm", "Form", true, "object", "Int", "key", "Int", "default", "Form"),
                nat("setInt", "None", true, "object", "Int", "key", "Int", "value", "Int"),
                nat("setFlt", "None", true, "object", "Int", "key", "Int", "value", "Float"),
                nat("setStr", "None", true, "object", "Int", "key", "Int", "value", "String"),
                nat("setObj", "None", true, "object", "Int", "key", "Int", "container", "Int"),
                nat("setForm", "None", true, "object", "Int", "key", "Int", "value", "Form"),
                nat("insertInt", "Int", true, "object", "Int", "key", "Int", "value", "Int"),
                nat("insertFlt", "Float", true, "object", "Int", "key", "Int", "value", "Float"),
                nat("insertStr", "String", true, "object", "Int", "key", "Int", "value", "String"),
                nat("insertObj", "Int", true, "object", "Int", "key", "Int", "container", "Int"),
                nat("insertForm", "Form", true, "object", "Int", "key", "Int", "value", "Form"),
                nat("hasKey", "Bool", true, "object", "Int", "key", "Int"),
                nat("valueType", "Int", true, "object", "Int", "key", "Int"),
                nat("allKeys", "Int", true, "object", "Int"),
                nat("allKeysPArray", "Int[]", true, "object", "Int"),
                nat("allValues", "Int", true, "object", "Int"),
                nat("removeKey", "Bool", true, "object", "Int", "key", "Int"),
                nat("count", "Int", true, "object", "Int"),
                nat("clear", "None", true, "object", "Int"),
                nat("addPairs", "None", true, "object", "Int", "source", "Int", "overrideDuplicates", "Bool"),
                nat("nextKey", "Int", true, "object", "Int", "previousKey", "Int", "endKey", "Int"),
                nat("getNthKey", "Int", true, "object", "Int", "keyIndex", "Int")
        ));

        m.put("JFormMap", Arrays.asList(
                nat("object", "Int", true),
                nat("getInt", "Int", true, "object", "Int", "key", "Form", "default", "Int"),
                nat("getFlt", "Float", true, "object", "Int", "key", "Form", "default", "Float"),
                nat("getStr", "String", true, "object", "Int", "key", "Form", "default", "String"),
                nat("getObj", "Int", true, "object", "Int", "key", "Form", "default", "Int"),
                nat("getForm", "Form", true, "object", "Int", "key", "Form", "default", "Form"),
                nat("setInt", "None", true, "object", "Int", "key", "Form", "value", "Int"),
                nat("setFlt", "None", true, "object", "Int", "key", "Form", "value", "Float"),
                nat("setStr", "None", true, "object", "Int", "key", "Form", "value", "String"),
                nat("setObj", "None", true, "object", "Int", "key", "Form", "container", "Int"),
                nat("setForm", "None", true, "object", "Int", "key", "Form", "value", "Form"),
                nat("insertInt", "Int", true, "object", "Int", "key", "Form", "value", "Int"),
                nat("insertFlt", "Float", true, "object", "Int", "key", "Form", "value", "Float"),
                nat("insertStr", "String", true, "object", "Int", "key", "Form", "value", "String"),
                nat("insertObj", "Int", true, "object", "Int", "key", "Form", "container", "Int"),
                nat("insertForm", "Form", true, "object", "Int", "key", "Form", "value", "Form"),
                nat("hasKey", "Bool", true, "object", "Int", "key", "Form"),
                nat("valueType", "Int", true, "object", "Int", "key", "Form"),
                nat("allKeys", "Int", true, "object", "Int"),
                nat("allKeysPArray", "Form[]", true, "object", "Int"),
                nat("allValues", "Int", true, "object", "Int"),
                nat("removeKey", "Bool", true, "object", "Int", "key", "Form"),
                nat("count", "Int", true, "object", "Int"),
                nat("clear", "None", true, "object", "Int"),
                nat("addPairs", "None", true, "object", "Int", "source", "Int", "overrideDuplicates", "Bool"),
                nat("nextKey", "Form", true, "object", "Int", "previousKey", "Form", "endKey", "Form"),
                nat("getNthKey", "Form", true, "object", "Int", "keyIndex", "Int")
        ));

        m.put("JArray", Arrays.asList(
                nat("object", "Int", true),
                nat("objectWithSize", "Int", true, "size", "Int"),
                nat("objectWithInts", "Int", true, "values", "Int[]"),
                nat("objectWithStrings", "Int", true, "values", "String[]"),
                nat("objectWithFloats", "Int", true, "values", "Float[]"),
                nat("objectWithBooleans", "Int", true, "values", "Bool[]"),
                nat("objectWithForms", "Int", true, "values", "Form[]"),
                nat("subArray", "Int", true, "object", "Int", "startIndex", "Int", "endIndex", "Int"),
                nat("addFromArray", "None", true, "object", "Int", "source", "Int", "insertAtIndex", "Int"),
                nat("addFromFormList", "None", true, "object", "Int", "source", "FormList", "insertAtIndex", "Int"),
                nat("getInt", "Int", true, "object", "Int", "index", "Int", "default", "Int"),
                nat("getFlt", "Float", true, "object", "Int", "index", "Int", "default", "Float"),
                nat("getStr", "String", true, "object", "Int", "index", "Int", "default", "String"),
                nat("getObj", "Int", true, "object", "Int", "index", "Int", "default", "Int"),
                nat("getForm", "Form", true, "object", "Int", "index", "Int", "default", "Form"),
                nat("findInt", "Int", true, "object", "Int", "value", "Int", "searchStartIndex", "Int"),
                nat("findFlt", "Int", true, "object", "Int", "value", "Float", "searchStartIndex", "Int"),
                nat("findStr", "Int", true, "object", "Int", "value", "String", "searchStartIndex", "Int"),
                nat("findObj", "Int", true, "object", "Int", "container", "Int", "searchStartIndex", "Int"),
                nat("findForm", "Int", true, "object", "Int", "value", "Form", "searchStartIndex", "Int"),
                nat("setInt", "None", true, "object", "Int", "index", "Int", "value", "Int"),
                nat("setFlt", "None", true, "object", "Int", "index", "Int", "value", "Float"),
                nat("setStr", "None", true, "object", "Int", "index", "Int", "value", "String"),
                nat("setObj", "None", true, "object", "Int", "index", "Int", "container", "Int"),
                nat("setForm", "None", true, "object", "Int", "index", "Int", "value", "Form"),
                nat("addInt", "None", true, "object", "Int", "value", "Int", "addToIndex", "Int"),
                nat("addFlt", "None", true, "object", "Int", "value", "Float", "addToIndex", "Int"),
                nat("addStr", "None", true, "object", "Int", "value", "String", "addToIndex", "Int"),
                nat("addObj", "None", true, "object", "Int", "container", "Int", "addToIndex", "Int"),
                nat("addForm", "None", true, "object", "Int", "value", "Form", "addToIndex", "Int"),
                nat("count", "Int", true, "object", "Int"),
                nat("clear", "None", true, "object", "Int"),
                nat("eraseIndex", "None", true, "object", "Int", "index", "Int"),
                nat("eraseRange", "None", true, "object", "Int", "first", "Int", "last", "Int"),
                nat("eraseInteger", "Int", true, "object", "Int", "value", "Int"),
                nat("eraseFloat", "Int", true, "object", "Int", "value", "Float"),
                nat("eraseString", "Int", true, "object", "Int", "value", "String"),
                nat("eraseObject", "Int", true, "object", "Int", "container", "Int"),
                nat("eraseForm", "Int", true, "object", "Int", "value", "Form"),
                nat("countInteger", "Int", true, "object", "Int", "value", "Int"),
                nat("countFloat", "Int", true, "object", "Int", "value", "Float"),
                nat("countString", "Int", true, "object", "Int", "value", "String"),
                nat("countObject", "Int", true, "object", "Int", "container", "Int"),
                nat("countForm", "Int", true, "object", "Int", "value", "Form"),
                nat("valueType", "Int", true, "object", "Int", "index", "Int"),
                nat("swapItems", "None", true, "object", "Int", "index1", "Int", "index2", "Int"),
                nat("sort", "Int", true, "object", "Int"),
                nat("unique", "Int", true, "object", "Int"),
                nat("reverse", "Int", true, "object", "Int"),
                nat("writeToIntegerPArray", "Bool", true, "object", "Int", "targetArray", "Int[]", "writeAtIdx", "Int", "stopWriteAtIdx", "Int", "readIdx", "Int", "defaultRead", "Int"),
                nat("writeToFloatPArray", "Bool", true, "object", "Int", "targetArray", "Float[]", "writeAtIdx", "Int", "stopWriteAtIdx", "Int", "readIdx", "Int", "defaultRead", "Float"),
                nat("writeToFormPArray", "Bool", true, "object", "Int", "targetArray", "Form[]", "writeAtIdx", "Int", "stopWriteAtIdx", "Int", "readIdx", "Int", "defaultRead", "Form"),
                nat("writeToStringPArray", "Bool", true, "object", "Int", "targetArray", "String[]", "writeAtIdx", "Int", "stopWriteAtIdx", "Int", "readIdx", "Int", "defaultRead", "String"),
                nat("asIntArray", "Int[]", true, "object", "Int"),
                nat("asFloatArray", "Float[]", true, "object", "Int"),
                nat("asStringArray", "String[]", true, "object", "Int"),
                nat("asFormArray", "Form[]", true, "object", "Int")
        ));

        m.put("JDB", Arrays.asList(
                nat("solveFlt", "Float", true, "path", "String", "default", "Float"),
                nat("solveInt", "Int", true, "path", "String", "default", "Int"),
                nat("solveStr", "String", true, "path", "String", "default", "String"),
                nat("solveObj", "Int", true, "path", "String", "default", "Int"),
                nat("solveForm", "Form", true, "path", "String", "default", "Form"),
                nat("solveFltSetter", "Bool", true, "path", "String", "value", "Float", "createMissingKeys", "Bool"),
                nat("solveIntSetter", "Bool", true, "path", "String", "value", "Int", "createMissingKeys", "Bool"),
                nat("solveStrSetter", "Bool", true, "path", "String", "value", "String", "createMissingKeys", "Bool"),
                nat("solveObjSetter", "Bool", true, "path", "String", "value", "Int", "createMissingKeys", "Bool"),
                nat("solveFormSetter", "Bool", true, "path", "String", "value", "Form", "createMissingKeys", "Bool"),
                nat("setObj", "None", true, "key", "String", "object", "Int"),
                nat("hasPath", "Bool", true, "path", "String"),
                nat("allKeys", "Int", true),
                nat("allValues", "Int", true),
                nat("writeToFile", "None", true, "path", "String"),
                nat("root", "Int", true)
        ));

        m.put("JFormDB", Arrays.asList(
                nat("setEntry", "None", true, "storageName", "String", "fKey", "Form", "entry", "Int"),
                nat("makeEntry", "Int", true, "storageName", "String", "fKey", "Form"),
                nat("findEntry", "Int", true, "storageName", "String", "fKey", "Form"),
                nat("solveFlt", "Float", true, "fKey", "Form", "path", "String", "default", "Float"),
                nat("solveInt", "Int", true, "fKey", "Form", "path", "String", "default", "Int"),
                nat("solveStr", "String", true, "fKey", "Form", "path", "String", "default", "String"),
                nat("solveObj", "Int", true, "fKey", "Form", "path", "String", "default", "Int"),
                nat("solveForm", "Form", true, "fKey", "Form", "path", "String", "default", "Form"),
                nat("solveFltSetter", "Bool", true, "fKey", "Form", "path", "String", "value", "Float", "createMissingKeys", "Bool"),
                nat("solveIntSetter", "Bool", true, "fKey", "Form", "path", "String", "value", "Int", "createMissingKeys", "Bool"),
                nat("solveStrSetter", "Bool", true, "fKey", "Form", "path", "String", "value", "String", "createMissingKeys", "Bool"),
                nat("solveObjSetter", "Bool", true, "fKey", "Form", "path", "String", "value", "Int", "createMissingKeys", "Bool"),
                nat("solveFormSetter", "Bool", true, "fKey", "Form", "path", "String", "value", "Form", "createMissingKeys", "Bool"),
                nat("hasPath", "Bool", true, "fKey", "Form", "path", "String"),
                nat("allKeys", "Int", true, "fKey", "Form", "key", "String"),
                nat("allValues", "Int", true, "fKey", "Form", "key", "String"),
                nat("getInt", "Int", true, "fKey", "Form", "key", "String"),
                nat("getFlt", "Float", true, "fKey", "Form", "key", "String"),
                nat("getStr", "String", true, "fKey", "Form", "key", "String"),
                nat("getObj", "Int", true, "fKey", "Form", "key", "String"),
                nat("getForm", "Form", true, "fKey", "Form", "key", "String"),
                nat("setInt", "None", true, "fKey", "Form", "key", "String", "value", "Int"),
                nat("setFlt", "None", true, "fKey", "Form", "key", "String", "value", "Float"),
                nat("setStr", "None", true, "fKey", "Form", "key", "String", "value", "String"),
                nat("setObj", "None", true, "fKey", "Form", "key", "String", "container", "Int"),
                nat("setForm", "None", true, "fKey", "Form", "key", "String", "value", "Form")
        ));

        m.put("JString", Arrays.asList(
                nat("wrap", "Int", true, "sourceText", "String", "charactersPerLine", "Int"),
                nat("generateUUID", "String", true),
                nat("decodeFormStringToForm", "Form", true, "formString", "String"),
                nat("decodeFormStringToFormId", "Int", true, "formString", "String"),
                nat("encodeFormToString", "String", true, "value", "Form"),
                nat("encodeFormIdToString", "String", true, "formId", "Int"),
                nat("stoul", "Int", true, "num_string", "String", "base", "Int")
        ));

        m.put("JAtomic", Arrays.asList(
                nat("fetchAddInt", "Int", true, "object", "Int", "path", "String", "value", "Int", "initialValue", "Int", "createMissingKeys", "Bool", "onErrorReturn", "Int"),
                nat("fetchAddFlt", "Float", true, "object", "Int", "path", "String", "value", "Float", "initialValue", "Float", "createMissingKeys", "Bool", "onErrorReturn", "Float"),
                nat("fetchMultInt", "Int", true, "object", "Int", "path", "String", "value", "Int", "initialValue", "Int", "createMissingKeys", "Bool", "onErrorReturn", "Int"),
                nat("fetchMultFlt", "Float", true, "object", "Int", "path", "String", "value", "Float", "initialValue", "Float", "createMissingKeys", "Bool", "onErrorReturn", "Float"),
                nat("fetchDivInt", "Int", true, "object", "Int", "path", "String", "value", "Int", "initialValue", "Int", "createMissingKeys", "Bool", "onErrorReturn", "Int"),
                nat("fetchDivFlt", "Float", true, "object", "Int", "path", "String", "value", "Float", "initialValue", "Float", "createMissingKeys", "Bool", "onErrorReturn", "Float"),
                nat("fetchModInt", "Int", true, "object", "Int", "path", "String", "value", "Int", "initialValue", "Int", "createMissingKeys", "Bool", "onErrorReturn", "Int"),
                nat("fetchAndInt", "Int", true, "object", "Int", "path", "String", "value", "Int", "initialValue", "Int", "createMissingKeys", "Bool", "onErrorReturn", "Int"),
                nat("fetchXorInt", "Int", true, "object", "Int", "path", "String", "value", "Int", "initialValue", "Int", "createMissingKeys", "Bool", "onErrorReturn", "Int"),
                nat("fetchOrInt", "Int", true, "object", "Int", "path", "String", "value", "Int", "initialValue", "Int", "createMissingKeys", "Bool", "onErrorReturn", "Int"),
                nat("exchangeInt", "Int", true, "object", "Int", "path", "String", "value", "Int", "createMissingKeys", "Bool", "onErrorReturn", "Int"),
                nat("exchangeFlt", "Float", true, "object", "Int", "path", "String", "value", "Float", "createMissingKeys", "Bool", "onErrorReturn", "Float"),
                nat("exchangeStr", "String", true, "object", "Int", "path", "String", "value", "String", "createMissingKeys", "Bool", "onErrorReturn", "String"),
                nat("exchangeObj", "Int", true, "object", "Int", "path", "String", "value", "Int", "createMissingKeys", "Bool", "onErrorReturn", "Int"),
                nat("exchangeForm", "Form", true, "object", "Int", "path", "String", "value", "Form", "createMissingKeys", "Bool", "onErrorReturn", "Form"),
                nat("compareExchangeInt", "Int", true, "object", "Int", "path", "String", "desired", "Int", "expected", "Int", "createMissingKeys", "Bool", "onErrorReturn", "Int"),
                nat("compareExchangeFlt", "Float", true, "object", "Int", "path", "String", "desired", "Float", "expected", "Float", "createMissingKeys", "Bool", "onErrorReturn", "Float"),
                nat("compareExchangeStr", "String", true, "object", "Int", "path", "String", "desired", "String", "expected", "String", "createMissingKeys", "Bool", "onErrorReturn", "String"),
                nat("compareExchangeObj", "Int", true, "object", "Int", "path", "String", "desired", "Int", "expected", "Int", "createMissingKeys", "Bool", "onErrorReturn", "Int"),
                nat("compareExchangeForm", "Form", true, "object", "Int", "path", "String", "desired", "Form", "expected", "Form", "createMissingKeys", "Bool", "onErrorReturn", "Form")
        ));

        m.put("JLua", Arrays.asList(
                nat("evalLuaFlt", "Float", true, "luaCode", "String", "transport", "Int", "default", "Float", "minimizeLifetime", "Bool"),
                nat("evalLuaInt", "Int", true, "luaCode", "String", "transport", "Int", "default", "Int", "minimizeLifetime", "Bool"),
                nat("evalLuaStr", "String", true, "luaCode", "String", "transport", "Int", "default", "String", "minimizeLifetime", "Bool"),
                nat("evalLuaObj", "Int", true, "luaCode", "String", "transport", "Int", "default", "Int", "minimizeLifetime", "Bool"),
                nat("evalLuaForm", "Form", true, "luaCode", "String", "transport", "Int", "default", "Form", "minimizeLifetime", "Bool"),
                nat("setStr", "Int", true, "key", "String", "value", "String", "transport", "Int"),
                nat("setFlt", "Int", true, "key", "String", "value", "Float", "transport", "Int"),
                nat("setInt", "Int", true, "key", "String", "value", "Int", "transport", "Int"),
                nat("setObj", "Int", true, "key", "String", "value", "Int", "transport", "Int"),
                nat("setForm", "Int", true, "key", "String", "value", "Form", "transport", "Int")
        ));

        /* MCM Helper v1.6.3 global API (MCM_ConfigBase comes with the mod itself) */
        m.put("MCM", Arrays.asList(
                nat("GetVersionCode", "Int", true),
                nat("IsInstalled", "Bool", true),
                nat("GetModSettingBool", "Bool", true, "a_modName", "String", "a_settingName", "String"),
                nat("GetModSettingInt", "Int", true, "a_modName", "String", "a_settingName", "String"),
                nat("GetModSettingFloat", "Float", true, "a_modName", "String", "a_settingName", "String"),
                nat("GetModSettingString", "String", true, "a_modName", "String", "a_settingName", "String"),
                nat("SetModSettingBool", "None", true, "a_modName", "String", "a_settingName", "String", "a_value", "Bool"),
                nat("SetModSettingInt", "None", true, "a_modName", "String", "a_settingName", "String", "a_value", "Int"),
                nat("SetModSettingFloat", "None", true, "a_modName", "String", "a_settingName", "String", "a_value", "Float"),
                nat("SetModSettingString", "None", true, "a_modName", "String", "a_settingName", "String", "a_value", "String")
        ));

        /* AddItemMenuSE v1.14 (14 native global functions) */
        m.put("AddItemMenuSE", Arrays.asList(
                nat("AIM_GetTranslation", "String", true, "key", "String"),
                nat("AIM_GetQuantity", "Int", true, "itemType", "Int"),
                nat("AIM_GetOrderListSize", "Int", true),
                nat("AIM_GetEntries", "String[]", true, "mode", "Int", "str", "String"),
                nat("AIM_GetItems", "Bool", true, "enrtyIndex", "Int", "lists", "FormList[]", "str", "String"),
                nat("AIM_Replace", "String", true, "str", "String", "target", "String", "replacement", "String"),
                nat("AIM_ReplaceArray", "String", true, "str", "String", "targets", "String[]", "replacements", "String[]"),
                nat("AIM_GetClipboardText", "String", true),
                nat("AIM_SetClipboardText", "Bool", true, "str", "String"),
                nat("AIM_GetNameSearchKeyCode", "Int", true),
                nat("AIM_GetQuantityChangeKeyCode", "Int", true),
                nat("AIM_GetSortOrderKeyCode", "Int", true),
                nat("AIM_GetClipboardKeyCode", "Int", true),
                nat("AIM_CloseContainerMenu", "None", true)
        ));

        /* Core Extended Vanilla SKSE64 scripts (ColorForm + NetImmerse) */
        m.put("ColorForm", Arrays.asList(
                nat("GetColor", "Int", false),
                nat("SetColor", "None", false, "color", "Int")
        ));

        m.put("NetImmerse", Arrays.asList(
                nat("HasNode", "Bool", true, "ref", "ObjectReference", "node", "String", "firstPerson", "Bool"),
                nat("GetNodeScale", "Float", true, "ref", "ObjectReference", "node", "String", "firstPerson", "Bool"),
                nat("SetNodeScale", "None", true, "ref", "ObjectReference", "node", "String", "scale", "Float", "firstPerson", "Bool"),
                nat("GetNodePositionX", "Float", true, "ref", "ObjectReference", "node", "String", "firstPerson", "Bool"),
                nat("GetNodePositionY", "Float", true, "ref", "ObjectReference", "node", "String", "firstPerson", "Bool"),
                nat("GetNodePositionZ", "Float", true, "ref", "ObjectReference", "node", "String", "firstPerson", "Bool"),
                nat("SetNodeLocalPosition", "Bool", true, "ref", "ObjectReference", "node", "String", "pos", "Float[]", "firstPerson", "Bool"),
                nat("SetNodeLocalRotationEuler", "Bool", true, "ref", "ObjectReference", "node", "String", "angles", "Float[]", "firstPerson", "Bool")
        ));

        /* Ultimate Combat SE 3.5 */
        m.put("UCPapyrus", Arrays.asList(
                nat("BlockNPCKillmove", "None", true, "b", "Bool"),
                nat("IsBlockNPCKillMove", "Bool", true),
                nat("BlockAttackStart", "None", true, "b", "Bool"),
                nat("IsBlockAttackStart", "Bool", true),
                nat("BlockAttackRelease", "None", true, "b", "Bool"),
                nat("IsBlockAttackRelease", "Bool", true),
                nat("BlockReloadStart", "None", true, "b", "Bool"),
                nat("IsBlockReloadStart", "Bool", true)
        ));

        /* powerofthree's Tweaks 1.18.0 */
        m.put("po3_Tweaks", Collections.singletonList(
                nat("IsTweakInstalled", "Bool", true, "asTweak", "String")
        ));

        /* Frozen Electrocuted Combustion 6.1.3 */
        m.put("FEC_Utility", Arrays.asList(
                nat("GetCauseOfDeath", "Int[]", true, "akActor", "Actor", "type", "Int"),
                nat("RemoveEffectsNotOfType", "None", true, "akActor", "Actor", "aiEffectType", "Int"),
                nat("SendFECResetEvent", "None", true, "akActor", "Actor", "aiType", "Int", "abReset3D", "Bool"),
                nat("ResetHead", "None", true, "akActor", "Actor"),
                nat("VaporizeUnderwear", "None", true, "akVictim", "Actor"),
                nat("GetPermanentDeathEffect", "Bool", true, "akActor", "Actor", "aiEffectType", "Int"),
                nat("GetTemporaryDeathEffect", "Bool", true, "akActor", "Actor", "aiEffectType", "Int"),
                nat("AssignPermanentDeathEffect", "None", true, "akActor", "Actor", "aiEffectType", "Int"),
                nat("AssignTemporaryDeathEffect", "None", true, "akActor", "Actor", "aiEffectType", "Int"),
                nat("RemoveTemporaryDeathEffect", "None", true, "akActor", "Actor", "aiEffectType", "Int"),
                nat("RegisterForFECReset", "None", true, "akActiveEffect", "ActiveMagicEffect", "aiType", "Int"),
                nat("UnregisterForFECReset", "None", true, "akActiveEffect", "ActiveMagicEffect", "aiType", "Int"),
                nat("UnregisterForAllFECResets", "None", true, "akActiveEffect", "ActiveMagicEffect"),
                nat("RegisterForFECReset_Form", "None", true, "akForm", "Form", "aiType", "Int"),
                nat("UnregisterForFECReset_Form", "None", true, "akForm", "Form", "aiType", "Int"),
                nat("UnregisterForAllFECResets_Form", "None", true, "akForm", "Form"),
                nat("GetRandomFlag", "Int", true, "aiMask", "Int", "aiCount", "Int"),
                evt("OnFECReset", "akActor", "Actor", "aiType", "Int", "abReset3D", "Bool")
        ));

        /* powerofthree's Papyrus Extender 6.5.2 */
        m.put("PO3_SKSEFunctions", Arrays.asList(
                nat("GetActiveEffects", "MagicEffect[]", true, "akActor", "Actor", "abShowInactive", "Bool"),
                nat("GetActorState", "Int", true, "akActor", "Actor"),
                nat("HasActiveSpell", "Bool", true, "akActor", "Actor", "akSpell", "Spell"),
                nat("HasDeferredKill", "Bool", true, "akActor", "Actor"),
                nat("HasSkin", "Bool", true, "akActor", "Actor", "akArmorToCheck", "Armor"),
                nat("IsActorInWater", "Bool", true, "akActor", "Actor"),
                nat("IsActorUnderwater", "Bool", true, "akActor", "Actor"),
                nat("IsLimbGone", "Bool", true, "akActor", "Actor", "aiLimb", "Int"),
                nat("IsQuadruped", "Bool", true, "akActor", "Actor"),
                nat("IsSoulTrapped", "Bool", true, "akActor", "Actor"),
                nat("AddAllEquippedItemsToArray", "Form[]", true, "akActor", "Actor"),
                nat("BlendColorWithSkinTone", "None", true, "akActor", "Actor", "akColor", "ColorForm", "aiBlendMode", "Int", "abAutoLuminance", "Bool", "afOpacity", "Float"),
                nat("FreezeActor", "None", true, "akActor", "Actor", "type", "Int", "abFreeze", "Bool"),
                nat("KillNoWait", "None", true, "akActor", "Actor"),
                nat("RemoveArmorOfType", "None", true, "akActor", "Actor", "afArmorType", "Int", "aiSlotsToSkip", "Int[]", "abEquippedOnly", "Bool"),
                nat("ReplaceArmorTextureSet", "None", true, "akActor", "Actor", "akArmor", "Armor", "akSourceTXST", "TextureSet", "akTargetTXST", "TextureSet", "aiTextureType", "Int"),
                nat("ReplaceFaceTextureSet", "None", true, "akActor", "Actor", "akMaleTXST", "TextureSet", "akFemaleTXST", "TextureSet", "aiTextureType", "Int"),
                nat("ReplaceSkinTextureSet", "None", true, "akActor", "Actor", "akMaleTXST", "TextureSet", "akFemaleTXST", "TextureSet", "aiSlotMask", "Int", "aiTextureType", "Int"),
                nat("ResetActor3D", "Bool", true, "akActor", "Actor", "asFolderName", "String"),
                nat("SetHairColor", "None", true, "akActor", "Actor", "akColor", "ColorForm"),
                nat("SetHeadPartAlpha", "None", true, "akActor", "Actor", "aiPartType", "Int", "afAlpha", "Float"),
                nat("SetSkinAlpha", "None", true, "akActor", "Actor", "afAlpha", "Float"),
                nat("ToggleHairWigs", "None", true, "akActor", "Actor", "abDisable", "Bool"),
                nat("UnequipAllOfType", "None", true, "akActor", "Actor", "afArmorType", "Int", "aiSlotsToSkip", "Int[]"),
                nat("SetParticleFullCount", "None", true, "akEffectShader", "EffectShader", "afParticleCount", "Float"),
                nat("SetParticlePersistentCount", "None", true, "akEffectShader", "EffectShader", "afParticleCount", "Float"),
                nat("EvaluateConditionList", "Bool", true, "akForm", "Form", "akActionRef", "ObjectReference", "akTargetRef", "ObjectReference"),
                nat("IsFormInMod", "Bool", true, "akForm", "Form", "asModName", "String"),
                nat("GetActorsByProcessingLevel", "Actor[]", true, "aiLevel", "Int"),
                nat("GetEffectArchetypeAsString", "String", true, "akMagicEffect", "MagicEffect"),
                nat("AddAllItemsToArray", "Form[]", true, "akRef", "ObjectReference", "abNoEquipped", "Bool", "abNoFavorited", "Bool", "abNoQuestItem", "Bool"),
                nat("GetClosestActorFromRef", "Actor", true, "akRef", "ObjectReference", "abIgnorePlayer", "Bool"),
                nat("HasArtObject", "Int", true, "akRef", "ObjectReference", "akArtObject", "Art", "abActive", "Bool"),
                nat("HasEffectShader", "Int", true, "akRef", "ObjectReference", "akShader", "EffectShader", "abActive", "Bool"),
                nat("HasNiExtraData", "Bool", true, "akRef", "ObjectReference", "asName", "String"),
                nat("IsQuestItem", "Bool", true, "akRef", "ObjectReference"),
                nat("IsVIP", "Bool", true, "akRef", "ObjectReference"),
                nat("RemoveAllModItems", "None", true, "akRef", "ObjectReference", "asModName", "String", "abOnlyUnequip", "Bool"),
                nat("ScaleObject3D", "None", true, "akRef", "ObjectReference", "asNodeName", "String", "afScale", "Float"),
                nat("SetupBodyPartGeometry", "None", true, "akRef", "ObjectReference", "akActor", "Actor"),
                nat("SetShaderType", "None", true, "akRef", "ObjectReference", "akTemplate", "ObjectReference", "asDiffusePath", "String", "aiShaderType", "Int", "aiTextureType", "Int", "abNoWeapons", "Bool", "abNoAlphaProperty", "Bool"),
                nat("StopAllShaders", "None", true, "akRef", "ObjectReference"),
                nat("ToggleChildNode", "None", true, "akRef", "ObjectReference", "asNodeName", "String", "abDisable", "Bool"),
                nat("GetPapyrusExtenderVersion", "Int[]", true),
                nat("GetProjectileType", "Int", true, "akProjectile", "Projectile"),
                nat("IntToString", "String", true, "aiValue", "Int", "abHex", "Bool"),
                nat("StringToInt", "Int", true, "asString", "String"),
                nat("GenerateRandomFloat", "Float", true, "afMin", "Float", "afMax", "Float"),
                nat("GenerateRandomInt", "Int", true, "aiMin", "Int", "aiMax", "Int"),
                nat("GetArtObject", "Art", true, "akEffect", "VisualEffect")
        ));

        m.put("PO3_Events_Alias", Arrays.asList(
                nat("RegisterForActorReanimateStart", "None", true, "akAlias", "Alias"),
                nat("UnregisterForActorReanimateStart", "None", true, "akAlias", "Alias"),
                nat("RegisterForActorReanimateStop", "None", true, "akAlias", "Alias"),
                nat("UnregisterForActorReanimateStop", "None", true, "akAlias", "Alias"),
                nat("RegisterForActorResurrected", "None", true, "akAlias", "Alias"),
                nat("UnregisterForActorResurrected", "None", true, "akAlias", "Alias"),
                nat("UnregisterForAllHitEventsEx", "None", true, "akRefAlias", "ReferenceAlias"),
                nat("RegisterForSoulTrapped", "None", true, "akAlias", "Alias"),
                nat("UnregisterForSoulTrapped", "None", true, "akAlias", "Alias"),
                nat("RegisterForMagicEffectApplyEx", "None", true, "akRefAlias", "ReferenceAlias", "akEffectFilter", "Form", "abMatch", "Bool"),
                nat("UnregisterForAllMagicEffectApplyEx", "None", true, "akRefAlias", "ReferenceAlias")
        ));

        m.put("PO3_Events_AME", Arrays.asList(
                nat("RegisterForActorReanimateStart", "None", true, "akActiveEffect", "ActiveMagicEffect"),
                nat("UnregisterForActorReanimateStart", "None", true, "akActiveEffect", "ActiveMagicEffect"),
                nat("RegisterForActorReanimateStop", "None", true, "akActiveEffect", "ActiveMagicEffect"),
                nat("UnregisterForActorReanimateStop", "None", true, "akActiveEffect", "ActiveMagicEffect"),
                nat("RegisterForActorResurrected", "None", true, "akActiveEffect", "ActiveMagicEffect"),
                nat("UnregisterForActorResurrected", "None", true, "akActiveEffect", "ActiveMagicEffect"),
                nat("UnregisterForAllHitEventsEx", "None", true, "akActiveEffect", "ActiveMagicEffect"),
                nat("RegisterForSoulTrapped", "None", true, "akActiveEffect", "ActiveMagicEffect"),
                nat("UnregisterForSoulTrapped", "None", true, "akActiveEffect", "ActiveMagicEffect"),
                nat("RegisterForMagicEffectApplyEx", "None", true, "akActiveEffect", "ActiveMagicEffect", "akEffectFilter", "Form", "abMatch", "Bool"),
                nat("UnregisterForAllMagicEffectApplyEx", "None", true, "akActiveEffect", "ActiveMagicEffect")
        ));

        m.put("PO3_Events_Form", Arrays.asList(
                nat("RegisterForActorReanimateStart", "None", true, "akForm", "Form"),
                nat("UnregisterForActorReanimateStart", "None", true, "akForm", "Form"),
                nat("RegisterForActorReanimateStop", "None", true, "akForm", "Form"),
                nat("UnregisterForActorReanimateStop", "None", true, "akForm", "Form"),
                nat("RegisterForActorResurrected", "None", true, "akForm", "Form"),
                nat("UnregisterForActorResurrected", "None", true, "akForm", "Form"),
                nat("UnregisterForAllHitEventsEx", "None", true, "akForm", "Form"),
                nat("RegisterForSoulTrapped", "None", true, "akForm", "Form"),
                nat("UnregisterForSoulTrapped", "None", true, "akForm", "Form"),
                nat("RegisterForMagicEffectApplyEx", "None", true, "akForm", "Form", "akEffectFilter", "Form", "abMatch", "Bool"),
                nat("UnregisterForAllMagicEffectApplyEx", "None", true, "akForm", "Form")
        ));

        /* Base Form type stubs referenced by PO3_SKSEFunctions */
        m.put("Debris", Collections.<FnSpec>emptyList());
        m.put("FootstepSet", Collections.<FnSpec>emptyList());
        m.put("LightingTemplate", Collections.<FnSpec>emptyList());
        m.put("MaterialObject", Collections.<FnSpec>emptyList());

        /* Wave 5: RaceMenu Anniversary Edition (skee64: CharGen + NiOverride) & Mu Dynamic NormalMap */
        m.put("CharGen", Arrays.asList(
                stubInt("GetScriptVersion", 4),
                nat("IsExternalEnabled", "Bool", true),
                nat("LoadPreset", "Bool", true, "characterName", "String"),
                nat("ClearPresets", "None", true),
                nat("LoadCharacterEx", "Bool", true, "akDestination", "Actor", "akRace", "Race", "characterName", "String", "flags", "Int"),
                nat("SavePreset", "None", true, "characterName", "String"),
                nat("LoadExternalCharacterEx", "Bool", true, "akDestination", "Actor", "akRace", "Race", "characterName", "String", "flags", "Int"),
                nat("DeleteFaceGenData", "Int", true, "actorBase", "ActorBase"),
                nat("SaveCharacterPreset", "None", true, "akSource", "Actor", "characterName", "String"),
                nat("ClearPreset", "Bool", true, "npc", "ActorBase"),
                nat("LoadCharacterPreset", "Bool", true, "akDestination", "Actor", "characterName", "String", "hairColor", "ColorForm"),
                nat("ExportSlot", "None", true, "fileName", "String"),
                nat("LoadCharacter", "Bool", true, "akDestination", "Actor", "akRace", "Race", "characterName", "String"),
                nat("DeleteCharacter", "None", true, "characterName", "String"),
                nat("LoadCharacterPresetEx", "Bool", true, "akDestination", "Actor", "characterName", "String", "hairColor", "ColorForm", "flags", "Int"),
                nat("LoadExternalCharacter", "Bool", true, "akDestination", "Actor", "akRace", "Race", "characterName", "String"),
                nat("SaveCharacter", "None", true, "characterName", "String"),
                nat("ExportHead", "None", true, "fileName", "String"),
                nat("SaveExternalCharacter", "None", true, "characterName", "String")
        ));

        m.put("NiOverride", Arrays.asList(
                stubInt("GetScriptVersion", 8),
                nat("UpdateNodeTransform", "None", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String"),
                nat("AddNodeOverrideString", "None", true, "ref", "ObjectReference", "isFemale", "Bool", "node", "String", "key", "Int", "index", "Int", "value", "String", "persist", "Bool"),
                nat("GetNodeOverrideFloat", "Float", true, "ref", "ObjectReference", "isFemale", "Bool", "node", "String", "key", "Int", "index", "Int"),
                nat("AddNodeTransformPosition", "None", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String", "key", "String", "pos", "Float[]"),
                nat("GetNodePropertyString", "String", true, "ref", "ObjectReference", "firstPerson", "Bool", "node", "String", "key", "Int", "index", "Int"),
                nat("GetNodePropertyBool", "Bool", true, "ref", "ObjectReference", "firstPerson", "Bool", "node", "String", "key", "Int", "index", "Int"),
                nat("RemoveNodeDestination", "Bool", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String"),
                nat("GetFloatExtraData", "Float", true, "akRef", "ObjectReference", "firstPerson", "Bool", "nodeName", "String", "dataName", "String"),
                nat("GetNodeTransformKeys", "String[]", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String"),
                nat("ReleaseTintTextureCache", "None", true),
                nat("GetMorphKeys", "String[]", true, "ref", "ObjectReference", "morphName", "String"),
                nat("ApplyNodeOverrides", "None", true, "ref", "ObjectReference"),
                nat("RevertOverlay", "None", true, "ref", "ObjectReference", "nodeName", "String", "armorMask", "Int", "addonMask", "Int"),
                nat("GetNumSpellFeetOverlays", "Int", true),
                nat("GetBooleanExtraData", "Bool", true, "akRef", "ObjectReference", "firstPerson", "Bool", "nodeName", "String", "dataName", "String"),
                nat("GetNodeOverrideInt", "Int", true, "ref", "ObjectReference", "isFemale", "Bool", "node", "String", "key", "Int", "index", "Int"),
                nat("GetNodeOverrideTextureSet", "TextureSet", true, "ref", "ObjectReference", "isFemale", "Bool", "node", "String", "key", "Int", "index", "Int"),
                nat("GetBodyMorph", "Float", true, "ref", "ObjectReference", "morphName", "String", "keyName", "String"),
                nat("GetNumSpellBodyOverlays", "Int", true),
                nat("GetNumFaceOverlays", "Int", true),
                nat("SetBodyMorph", "None", true, "ref", "ObjectReference", "morphName", "String", "keyName", "String", "value", "Float"),
                nat("ClearMorphValue", "None", true, "ref", "ObjectReference", "morphName", "String"),
                nat("AddNodeTransformRotation", "None", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String", "key", "String", "rotation", "Float[]"),
                nat("RemoveNodeTransformScale", "Bool", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String", "key", "String"),
                nat("RemoveNodeTransformPosition", "Bool", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String", "key", "String"),
                nat("ClearBodyMorph", "None", true, "ref", "ObjectReference", "morphName", "String", "keyName", "String"),
                nat("RemoveOverlays", "None", true, "ref", "ObjectReference"),
                nat("AddNodeOverrideInt", "None", true, "ref", "ObjectReference", "isFemale", "Bool", "node", "String", "key", "Int", "index", "Int", "value", "Int", "persist", "Bool"),
                nat("GetNumFeetOverlays", "Int", true),
                nat("AddNodeOverrideTextureSet", "None", true, "ref", "ObjectReference", "isFemale", "Bool", "node", "String", "key", "Int", "index", "Int", "value", "TextureSet", "persist", "Bool"),
                nat("HasNodeTransformPosition", "Bool", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String", "key", "String"),
                nat("ClearMorphs", "None", true, "ref", "ObjectReference"),
                nat("ApplyWeaponOverrides", "None", true, "ref", "ObjectReference"),
                nat("GetStringsExtraData", "String[]", true, "akRef", "ObjectReference", "firstPerson", "Bool", "nodeName", "String", "dataName", "String"),
                nat("GetNodeTransformRotation", "Float[]", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String", "key", "String", "type", "Int"),
                nat("RevertHeadOverlays", "None", true, "ref", "ObjectReference"),
                nat("GetNodePropertyInt", "Int", true, "ref", "ObjectReference", "firstPerson", "Bool", "node", "String", "key", "Int", "index", "Int"),
                nat("ClearBodyMorphKeys", "None", true, "ref", "ObjectReference", "keyName", "String"),
                nat("GetIntegerExtraData", "Int", true, "akRef", "ObjectReference", "firstPerson", "Bool", "nodeName", "String", "dataName", "String"),
                nat("GetNodeDestination", "String", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String"),
                nat("SetNodeDestination", "None", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String", "destination", "String"),
                nat("RemoveAllTransforms", "None", true),
                nat("RemoveAllReferenceTransforms", "None", true, "akRef", "ObjectReference"),
                nat("UpdateAllReferenceTransforms", "None", true, "akRef", "ObjectReference"),
                nat("RemoveNodeTransformRotation", "Bool", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String", "key", "String"),
                nat("RemoveNodeTransformScaleMode", "Bool", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String", "key", "String"),
                nat("GetNodeTransformScaleMode", "Float", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String", "key", "String"),
                nat("AddNodeTransformScale", "None", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String", "key", "String", "scale", "Float"),
                nat("HasNodeTransformScaleMode", "Bool", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String", "key", "String"),
                nat("GetMorphValue", "Float", true, "ref", "ObjectReference", "morphName", "String"),
                nat("AddNodeOverrideBool", "None", true, "ref", "ObjectReference", "isFemale", "Bool", "node", "String", "key", "Int", "index", "Int", "value", "Bool", "persist", "Bool"),
                nat("GetNodeTransformScale", "Float", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String", "key", "String"),
                nat("AddNodeTransformScaleMode", "None", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String", "key", "String", "scaleMode", "Int"),
                nat("GetNodeTransformPosition", "Float[]", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String", "key", "String"),
                nat("SetMorphValue", "None", true, "ref", "ObjectReference", "morphName", "String", "value", "Float"),
                nat("UpdateModelWeight", "None", true, "ref", "ObjectReference"),
                nat("RevertHeadOverlay", "None", true, "ref", "ObjectReference", "nodeName", "String", "partType", "Int", "shaderType", "Int"),
                nat("GetNodeOverrideBool", "Bool", true, "ref", "ObjectReference", "isFemale", "Bool", "node", "String", "key", "Int", "index", "Int"),
                nat("GetNodeOverrideString", "String", true, "ref", "ObjectReference", "isFemale", "Bool", "node", "String", "key", "Int", "index", "Int"),
                nat("EnableTintTextureCache", "None", true),
                nat("GetNodeTransformNames", "String[]", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool"),
                nat("HasNodeTransformRotation", "Bool", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String", "key", "String"),
                nat("HasNodeTransformScale", "Bool", true, "akRef", "ObjectReference", "firstPerson", "Bool", "isFemale", "Bool", "nodeName", "String", "key", "String"),
                nat("GetNumSpellFaceOverlays", "Int", true),
                nat("AddNodeOverrideFloat", "None", true, "ref", "ObjectReference", "isFemale", "Bool", "node", "String", "key", "Int", "index", "Int", "value", "Float", "persist", "Bool"),
                nat("AddOverlays", "None", true, "ref", "ObjectReference"),
                nat("GetNumBodyOverlays", "Int", true),
                nat("ApplyOverrides", "None", true, "ref", "ObjectReference"),
                nat("ApplySkinOverrides", "None", true, "ref", "ObjectReference"),
                nat("GetNumSpellHandOverlays", "Int", true),
                nat("GetNumHandOverlays", "Int", true),
                nat("GetStringExtraData", "String", true, "akRef", "ObjectReference", "firstPerson", "Bool", "nodeName", "String", "dataName", "String"),
                nat("HasOverlays", "Bool", true, "ref", "ObjectReference"),
                nat("GetNodePropertyFloat", "Float", true, "ref", "ObjectReference", "firstPerson", "Bool", "node", "String", "key", "Int", "index", "Int"),
                nat("GetMorphNames", "String[]", true, "ref", "ObjectReference")
        ));

        m.put("MuDynamicNormalMap", Arrays.asList(
                nat("GetVersion", "Int", true),
                nat("GetArmorSlotBit", "Int", true, "a_slot", "Int"),
                nat("QUpdateNormalmap", "None", true, "a_actor", "Actor", "armorSlotBit", "Int"),
                nat("SetDetailStrength", "None", true, "a_actor", "Actor", "strength", "Float"),
                nat("SetNormalMap", "Int", true, "a_actor", "Actor", "filePath", "String", "type", "Int"),
                stubInt("headBit", 0x1),
                stubInt("bodyBit", 0x4),
                stubInt("handsBit", 0x8),
                stubInt("feetBit", 0x80),
                stubInt("skinBit", 0x8C),
                stubInt("skinWithHeadBit", 0x8D),
                stubInt("skinWithGenitalBit", 0x40008C),
                stubInt("skinWithHeadAndGenitalBit", 0x40008D),
                stubInt("allBit", -1)
        ));

        m.put("DynamicHDT", Arrays.asList(
                nat("ReloadPhysicsFile", "Bool", true, "on_actor", "Actor", "on_ARMA_item", "ArmorAddon", "new_physics_file_path", "String", "persist", "Bool", "verbose_log", "Bool"),
                nat("SwapPhysicsFile", "Bool", true, "on_actor", "Actor", "old_physics_file_path", "String", "new_physics_file_path", "String", "persist", "Bool", "verbose_log", "Bool"),
                nat("QueryCurrentPhysicsFile", "String", true, "on_actor", "Actor", "on_ARMA_item", "ArmorAddon", "verbose_log", "Bool"),
                nat("TogglePhysics", "Bool[]", true, "actor", "Actor", "boneNames", "String[]", "on", "Bool"),
                nat("ResetPhysics", "None", true, "actor", "Actor", "full", "Bool")
        ));

        return m;
    }

    /**
     * Generates all 54 {@code .pex} scripts (11 losslessly extended vanilla scripts + 43 clean-room
     * SKSE/plugin scripts) into {@code outScriptsDir}.
     */
    public static void generateScriptsToDir(
            File miscBsa, File outScriptsDir, GenerateResult res, ProgressCallback cb
    ) throws IOException {
        if (miscBsa == null || !miscBsa.isFile()) {
            throw new IOException("Skyrim - Misc.bsa fehlt: "
                    + (miscBsa == null ? "(null)" : miscBsa.getAbsolutePath()));
        }
        if (!outScriptsDir.isDirectory() && !outScriptsDir.mkdirs()) {
            throw new IOException("Kann Scripts-Verzeichnis nicht anlegen: " + outScriptsDir.getAbsolutePath());
        }

        Map<String, List<FnSpec>> vanillaSpecs = vanillaExtensionSpecs();
        Map<String, List<FnSpec>> skseSpecs = standaloneSkseSpecs();
        int total = vanillaSpecs.size() + skseSpecs.size();
        int done = 0;

        Set<String> wantBsa = new HashSet<>();
        for (String cls : vanillaSpecs.keySet()) {
            wantBsa.add(("scripts/" + cls + ".pex").toLowerCase(Locale.ROOT));
        }
        if (cb != null) cb.onProgress(0, total, "Lese Skyrim - Misc.bsa...");
        Map<String, byte[]> extracted = Se64HavokPackfile.extractFromBsa(miscBsa, wantBsa);

        for (Map.Entry<String, List<FnSpec>> e : vanillaSpecs.entrySet()) {
            String cls = e.getKey();
            String relLow = ("scripts/" + cls + ".pex").toLowerCase(Locale.ROOT);
            byte[] vanillaBytes = extracted.get(relLow);
            if (vanillaBytes == null) {
                throw new IOException("Vanilla-PEX fehlt in Skyrim - Misc.bsa: " + relLow);
            }
            if (cb != null) cb.onProgress(done, total, "Erweitere " + cls + ".pex...");
            byte[] outBytes = extendPex(vanillaBytes, e.getValue());
            writeFileBytes(new File(outScriptsDir, cls + ".pex"), outBytes);
            res.scriptsWritten++;
            res.vanillaExtendedCount++;
            for (FnSpec fs : e.getValue()) {
                if (fs.isNative) res.nativeFunctionsDeclared++;
            }
            done++;
        }

        for (Map.Entry<String, List<FnSpec>> e : skseSpecs.entrySet()) {
            String cls = e.getKey();
            if (cb != null) cb.onProgress(done, total, "Erzeuge " + cls + ".pex...");
            byte[] outBytes = buildCleanRoomPex(cls, e.getValue());
            writeFileBytes(new File(outScriptsDir, cls + ".pex"), outBytes);
            res.scriptsWritten++;
            res.skseGeneratedCount++;
            for (FnSpec fs : e.getValue()) {
                if (fs.isNative) res.nativeFunctionsDeclared++;
            }
            done++;
        }
    }

    /**
     * Generates all 54 SKSE64 {@code .pex} scripts, ensures {@code SKSE/Plugins/StorageUtilData/},
     * {@code SKSE/Plugins/JCUser/}, {@code SKSE/Plugins/CharGen/Presets/}, and {@code MCM/Settings/},
     * registers managed mod {@code se64-skse-core}, and deploys into {@code <runDir>/Mods/Scripts/}.
     */
    public static GenerateResult generateIntoManagedMod(
            File runDir, Se64VortexCatalog.VortexState state, ProgressCallback cb
    ) {
        GenerateResult res = new GenerateResult();
        if (runDir == null || state == null) {
            res.error = "Ung\u00FCltiges runDir oder Mod-Catalog.";
            return res;
        }
        File tmpFilesDir = new File(runDir, "ModCatalog/" + GENERATED_MOD_ID + "/.files-tmp-" + System.currentTimeMillis());
        try {
            File storageDir = new File(runDir, "SKSE/Plugins/StorageUtilData");
            if (storageDir.isDirectory() || storageDir.mkdirs()) {
                res.storageDirCreated = true;
            }
            new File(runDir, "SKSE/Plugins/JCUser").mkdirs();
            new File(runDir, "SKSE/Plugins/CharGen/Presets").mkdirs();
            new File(runDir, "SKSE/Plugins/hdtSMP64").mkdirs();
            new File(runDir, "SKSE/Plugins/MPF").mkdirs();
            new File(runDir, "MCM/Settings").mkdirs();
            File miscBsa = new File(runDir, "Game/Data/Skyrim - Misc.bsa");
            File outScriptsDir = new File(tmpFilesDir, "Scripts");
            generateScriptsToDir(miscBsa, outScriptsDir, res, cb);

            if (cb != null) cb.onProgress(55, 55, "Deploy se64-skse-core...");
            Se64VortexCatalog.ManagedMod mod = Se64VortexCatalog.registerGeneratedOutputMod(
                    runDir,
                    state,
                    GENERATED_MOD_ID,
                    "SE64 SKSE64 Core (.pex)",
                    "In-App SE64-SKSE64 (" + res.scriptsWritten + " .pex)",
                    Se64VortexCatalog.ModCategory.UI_AUDIO,
                    tmpFilesDir);
            Se64VortexCatalog.DeployResult dr = Se64VortexCatalog.deployActiveProfile(runDir, state, null);
            if (!dr.error.isEmpty()) {
                throw new IOException(dr.error);
            }
            res.outputMod = mod;
            return res;
        } catch (Exception e) {
            deleteRecursive(tmpFilesDir);
            res.error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return res;
        }
    }

    /**
     * Upgrades previously deployed SKSE core and vanilla-extended {@code .pex} scripts in-place
     * (losslessly for vanilla scripts) whenever required functions are missing.
     */
    public static boolean ensureSksePexUpToDate(File runDir) throws IOException {
        if (runDir == null) return false;
        boolean updated = false;
        Map<String, List<FnSpec>> skseSpecs = standaloneSkseSpecs();
        String[][] standaloneUpgrades = {
                { "SKSE", "getscriptversionrelease" },
                { "NiOverride", "getscriptversion" },
                { "UI", "opencustommenu" },
                { "UI", "invoke" },
                { "NetImmerse", "setnodelocalposition" }
        };
        for (String[] item : standaloneUpgrades) {
            String cls = item[0];
            String reqFn = item[1];
            List<FnSpec> specs = skseSpecs.get(cls);
            if (specs == null) continue;
            File[] cands = {
                    new File(runDir, "Mods/Scripts/" + cls + ".pex"),
                    new File(runDir, "Mods/scripts/" + cls.toLowerCase(Locale.ROOT) + ".pex"),
                    new File(runDir, "ModCatalog/" + GENERATED_MOD_ID + "/files/Scripts/" + cls + ".pex"),
                    new File(runDir, "ModStaging/" + GENERATED_MOD_ID + "/files/Scripts/" + cls + ".pex")
            };
            byte[] fresh = null;
            for (File f : cands) {
                if (!f.isFile()) continue;
                boolean needs = false;
                try {
                    byte[] existing = java.nio.file.Files.readAllBytes(f.toPath());
                    ParsedPexSummary sum = inspectPex(existing);
                    if (!sum.fnFlagsByLower.containsKey(reqFn)) needs = true;
                } catch (Exception e) {
                    needs = true;
                }
                if (needs) {
                    if (fresh == null) fresh = buildCleanRoomPex(cls, specs);
                    try {
                        writeFileBytes(f, fresh);
                        updated = true;
                    } catch (IOException ignore) {}
                }
            }
        }
        Map<String, List<FnSpec>> vanillaSpecs = vanillaExtensionSpecs();
        String[][] vanillaUpgrades = {
                { "Utility", "getiniint", "resizeformarray" },
                { "Game", "isplugininstalled", "getcamerastate" },
                { "Actor", "queueninodeupdate", "isswimming" },
                { "ObjectReference", "getnumitems", "getnumitems" },
                { "Form", "isplayable", "isplayable" },
                { "Armor", "isshield", "isshield" },
                { "Weapon", "getstagger", "getstagger" }
        };
        for (String[] item : vanillaUpgrades) {
            String cls = item[0];
            String req1 = item[1];
            String req2 = item[2];
            List<FnSpec> specs = vanillaSpecs.get(cls);
            if (specs == null) continue;
            File[] cands = {
                    new File(runDir, "Mods/Scripts/" + cls + ".pex"),
                    new File(runDir, "Mods/scripts/" + cls.toLowerCase(Locale.ROOT) + ".pex"),
                    new File(runDir, "ModCatalog/" + GENERATED_MOD_ID + "/files/Scripts/" + cls + ".pex")
            };
            for (File f : cands) {
                if (!f.isFile()) continue;
                try {
                    byte[] existing = java.nio.file.Files.readAllBytes(f.toPath());
                    ParsedPexSummary sum = inspectPex(existing);
                    if (!sum.fnFlagsByLower.containsKey(req1)
                            || !sum.fnFlagsByLower.containsKey(req2)) {
                        byte[] extended = extendPex(existing, specs);
                        writeFileBytes(f, extended);
                        updated = true;
                    }
                } catch (Exception ignore) {}
            }
        }
        return updated;
    }

    private static void writeFileBytes(File f, byte[] data) throws IOException {
        File p = f.getParentFile();
        if (p != null && !p.isDirectory() && !p.mkdirs()) {
            throw new IOException("Kann Verzeichnis nicht anlegen: " + p.getAbsolutePath());
        }
        if (f.exists() && !f.canWrite()) {
            f.delete();
        }
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] ch = f.listFiles();
        if (ch != null) {
            for (File c : ch) deleteRecursive(c);
        }
        f.delete();
    }
}
