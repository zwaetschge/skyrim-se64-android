package com.plum.se64;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * Pure-Java streaming 7-Zip ({@code .7z}) & RAR4 archive inspector and extractor (zero external
 * libraries, zero {@code android.*} dependencies).
 *
 * <p>Supports raw and compressed 7z headers ({@code 0x01}/{@code 0x17}), {@code Copy (00)},
 * {@code LZMA1 (030101)}, {@code LZMA2 (21)}, {@code Delta (03)}, {@code x86 BCJ (03030103)},
 * {@code BCJ2 (0303011b)} coder pipelines, O(dictSize) streaming extraction with CRC32 verification,
 * RAR4 header scanning / Stored ({@code 0x30}) / UnpVer 29 LZ-Huffman ({@code 0x31..0x35}) + standard VM
 * filters ({@code E8}, {@code E8E9}, {@code DELTA}, {@code RGB}, {@code AUDIO}), and RAR5 Stored /
 * {@code ver=0} LZ50 + standard filters ({@code DELTA}, {@code E8}, {@code E8E9}, {@code ARM}).
 */
public final class Se64SevenZipExtractor {
    static final class MissingZipDirectoryException extends IOException {
        MissingZipDirectoryException() { super("ZIP_EOCD_MISSING"); }
    }

    private static final byte[] MAGIC_7Z = {'7', 'z', (byte) 0xBC, (byte) 0xAF, 0x27, 0x1C};
    private static final byte[] MAGIC_RAR4 = {'R', 'a', 'r', '!', 0x1A, 0x07, 0x00};
    private static final byte[] MAGIC_RAR5 = {'R', 'a', 'r', '!', 0x1A, 0x07, 0x01, 0x00};
    private static final int MAX_AUX_STREAM_BYTES = 64 * 1024 * 1024;
    private static final long MAX_DICT_ALLOC = 256L * 1024 * 1024;

    private Se64SevenZipExtractor() {}

    public interface ByteSource extends Closeable {
        long size() throws IOException;
        void readFully(long pos, byte[] dst, int off, int len) throws IOException;
        InputStream openSlice(long pos, long len);
    }

    public static final class FileByteSource implements ByteSource {
        private final RandomAccessFile raf;
        private final long length;

        public FileByteSource(File f) throws IOException {
            this.raf = new RandomAccessFile(f, "r");
            this.length = raf.length();
        }

        @Override public long size() { return length; }

        @Override public synchronized void readFully(long pos, byte[] dst, int off, int len) throws IOException {
            raf.seek(pos);
            raf.readFully(dst, off, len);
        }

        @Override public InputStream openSlice(long pos, long len) {
            return new SourceSliceInputStream(this, pos, len);
        }

        @Override public void close() throws IOException { raf.close(); }
    }

    public static final class ChannelByteSource implements ByteSource {
        private final FileChannel channel;
        private final Closeable owner;
        private final long length;

        public ChannelByteSource(FileChannel channel, Closeable owner) throws IOException {
            this.channel = channel;
            this.owner = owner;
            this.length = channel.size();
        }

        @Override public long size() { return length; }

        @Override public synchronized void readFully(long pos, byte[] dst, int off, int len) throws IOException {
            ByteBuffer bb = ByteBuffer.wrap(dst, off, len);
            long cur = pos;
            while (bb.hasRemaining()) {
                int r = channel.read(bb, cur);
                if (r < 0) throw new EOFException("Unexpected EOF at " + cur);
                cur += r;
            }
        }

        @Override public InputStream openSlice(long pos, long len) {
            return new SourceSliceInputStream(this, pos, len);
        }

        @Override public void close() throws IOException {
            if (owner != null) owner.close();
            else channel.close();
        }
    }

    private static final class SourceSliceInputStream extends InputStream {
        private final ByteSource src;
        private long pos;
        private long remaining;

        SourceSliceInputStream(ByteSource src, long pos, long len) {
            this.src = src;
            this.pos = pos;
            this.remaining = Math.max(0L, len);
        }

        @Override public int read() throws IOException {
            byte[] b = new byte[1];
            int n = read(b, 0, 1);
            return n <= 0 ? -1 : (b[0] & 0xFF);
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int want = (int) Math.min(len, remaining);
            src.readFully(pos, b, off, want);
            pos += want;
            remaining -= want;
            return want;
        }
    }

    public interface ProgressCb {
        void onProgress(int done, int total, String label);
    }

    /* ==================== 7z Metadata Structures ==================== */

    private static final class CoderInfo {
        byte[] id = new byte[0];
        int numInStreams = 1;
        int numOutStreams = 1;
        byte[] props = new byte[0];
        int firstInIndex;
        int firstOutIndex;
    }

    private static final class BindPair {
        int inIndex;
        int outIndex;
    }

    private static final class Folder {
        final List<CoderInfo> coders = new ArrayList<>();
        final List<BindPair> bindPairs = new ArrayList<>();
        final List<Integer> packedIndices = new ArrayList<>();
        long[] unpackSizes = new long[0];
        int totalInStreams;
        int totalOutStreams;
        int finalOutIndex;
        int firstPackStreamIndex;
        boolean hasUnpackCrc;
        long unpackCrc;

        long totalUnpackSize() {
            return (finalOutIndex >= 0 && finalOutIndex < unpackSizes.length)
                    ? unpackSizes[finalOutIndex] : 0L;
        }
    }

    private static final class StreamsInfo {
        long packPos;
        long[] packSizes = new long[0];
        long[] packOffsets = new long[0];
        final List<Folder> folders = new ArrayList<>();
        int[] numSubStreams = new int[0];
        long[] subSizes = new long[0];
        boolean[] subHasCrc = new boolean[0];
        long[] subCrcs = new long[0];
    }

    public static final class EntryInfo {
        public String path = "";
        public int folderIndex = -1;
        public long offsetInFolder;
        public long size;
        public boolean isDir;
        public boolean hasCrc;
        public long crc32;
    }

    public static final class ArchiveIndex {
        public final List<EntryInfo> entries = new ArrayList<>();
        StreamsInfo streams = new StreamsInfo();

        public long folderUnpackSize(int folderIndex) {
            if (folderIndex < 0 || folderIndex >= streams.folders.size()) return 0L;
            return streams.folders.get(folderIndex).totalUnpackSize();
        }
    }

    public static final class RarInspection {
        public boolean isRar4;
        public boolean isRar5;
        public boolean allStored;
        public boolean allSupportedLz29;
        public final List<String> entries = new ArrayList<>();
        public final List<Long> dataOffsets = new ArrayList<>();
        public final List<Long> dataSizes = new ArrayList<>();
        public final List<Long> unpackedSizes = new ArrayList<>();
        public final List<Long> fileCrcs = new ArrayList<>();
        public final List<Boolean> hasCrcs = new ArrayList<>();
        public final List<Integer> methods = new ArrayList<>();
        public final List<Integer> unpVers = new ArrayList<>();
        public final List<Integer> fileFlags = new ArrayList<>();
        public final List<Integer> dictSizes = new ArrayList<>();
    }

    public static final class ZipEntryRecord {
        public String name = "";
        public int method;
        public long crc32;
        public long compSize;
        public long uncompSize;
        public long localHeaderOffset;
        public boolean isDir;
    }

    /* ==================== Public API ==================== */

    public static ArchiveIndex inspectArchive(ByteSource src) throws IOException {
        byte[] sig = new byte[32];
        if (src.size() < 32) throw new IOException("Datei zu klein f\u00FCr 7z-Header");
        src.readFully(0, sig, 0, 32);
        for (int i = 0; i < 6; i++) {
            if (sig[i] != MAGIC_7Z[i]) throw new IOException("Keine g\u00FCltige 7z-Signatur");
        }
        int startHeaderCrc = u32leInt(sig, 8);
        CRC32 crc = new CRC32();
        crc.update(sig, 12, 20);
        if ((int) crc.getValue() != startHeaderCrc) {
            throw new IOException("7z-Startheader CRC-Fehler");
        }
        long nextOffset = u64le(sig, 12);
        long nextSizeLong = u64le(sig, 20);
        int nextCrc = u32leInt(sig, 28);
        if (nextSizeLong < 0 || nextSizeLong > 128L * 1024 * 1024 || 32L + nextOffset + nextSizeLong > src.size()) {
            throw new IOException("Ung\u00FCltiger 7z-Header-Offset");
        }
        byte[] rawHdr = new byte[(int) nextSizeLong];
        if (rawHdr.length > 0) {
            src.readFully(32L + nextOffset, rawHdr, 0, rawHdr.length);
            CRC32 hCrc = new CRC32();
            hCrc.update(rawHdr);
            if ((int) hCrc.getValue() != nextCrc) throw new IOException("7z-Header CRC-Fehler");
        }
        return parseHeaderBytes(src, rawHdr, 0);
    }

    public static byte[] readEntryBytes(ByteSource src, ArchiveIndex idx, EntryInfo entry, int maxBytes)
            throws IOException {
        if (entry == null || entry.isDir) return new byte[0];
        if (entry.size > maxBytes) {
            throw new IOException("Eintrag zu gross (" + entry.size + " B > " + maxBytes + "): " + entry.path);
        }
        if (entry.size == 0) return new byte[0];
        Folder f = idx.streams.folders.get(entry.folderIndex);
        long needEnd = entry.offsetInFolder + entry.size;
        ByteArrayOutputStream baos = new ByteArrayOutputStream((int) entry.size);
        try (InputStream stream = openFolderStream(src, idx.streams, f)) {
            skipExact(stream, entry.offsetInFolder);
            byte[] buf = new byte[32768];
            long left = entry.size;
            while (left > 0) {
                int r = stream.read(buf, 0, (int) Math.min(buf.length, left));
                if (r <= 0) throw new EOFException("Unerwartetes Stream-Ende bei " + entry.path
                        + " (need=" + needEnd + ")");
                baos.write(buf, 0, r);
                left -= r;
            }
        }
        byte[] out = baos.toByteArray();
        verifyEntryCrc(entry, out);
        return out;
    }

    /**
     * Reads multiple entries from a 7z archive into memory, opening each solid/non-solid folder
     * AT MOST ONCE and stopping as soon as its last wanted entry is read.
     */
    public static Map<String, byte[]> readMultipleEntries(
            ByteSource src, ArchiveIndex idx, List<EntryInfo> wanted, int maxBytesPerEntry)
            throws IOException {
        Map<String, byte[]> out = new LinkedHashMap<>();
        if (src == null || idx == null || wanted == null || wanted.isEmpty()) return out;

        Map<Integer, List<EntryInfo>> byFolder = new LinkedHashMap<>();
        for (EntryInfo e : wanted) {
            if (e == null || e.isDir || e.size < 0 || e.size > maxBytesPerEntry) continue;
            if (e.size == 0 || e.folderIndex < 0) {
                out.put(e.path, new byte[0]);
                continue;
            }
            List<EntryInfo> list = byFolder.get(e.folderIndex);
            if (list == null) {
                list = new ArrayList<>();
                byFolder.put(e.folderIndex, list);
            }
            list.add(e);
        }

        for (Map.Entry<Integer, List<EntryInfo>> kv : byFolder.entrySet()) {
            Folder folder = idx.streams.folders.get(kv.getKey());
            List<EntryInfo> list = kv.getValue();
            Collections.sort(list, new Comparator<EntryInfo>() {
                @Override public int compare(EntryInfo a, EntryInfo b) {
                    return Long.compare(a.offsetInFolder, b.offsetInFolder);
                }
            });
            try (InputStream stream = openFolderStream(src, idx.streams, folder)) {
                long cursor = 0;
                for (EntryInfo e : list) {
                    if (e.offsetInFolder < cursor) {
                        /* Overlapping hardlink or duplicate offset within same folder: skip or ignore safely. */
                        continue;
                    }
                    if (e.offsetInFolder > cursor) {
                        skipExact(stream, e.offsetInFolder - cursor);
                        cursor = e.offsetInFolder;
                    }
                    byte[] data = new byte[(int) e.size];
                    readFullyStream(stream, data, 0, data.length);
                    cursor += e.size;
                    verifyEntryCrc(e, data);
                    out.put(e.path, data);
                }
            }
        }
        return out;
    }

    public static int extractSelected(
            ByteSource src,
            ArchiveIndex idx,
            Map<String, File> lowerPathToDest,
            ProgressCb cb) throws IOException {
        if (lowerPathToDest == null || lowerPathToDest.isEmpty()) return 0;
        Map<Integer, List<EntryInfo>> byFolder = new LinkedHashMap<>();
        int totalWanted = 0;
        for (EntryInfo e : idx.entries) {
            if (e.isDir) continue;
            File dst = lowerPathToDest.get(e.path.toLowerCase(Locale.ROOT));
            if (dst == null) continue;
            List<EntryInfo> list = byFolder.get(e.folderIndex);
            if (list == null) {
                list = new ArrayList<>();
                byFolder.put(e.folderIndex, list);
            }
            list.add(e);
            totalWanted++;
        }
        return streamExtractGrouped(src, idx, byFolder, lowerPathToDest, null, totalWanted, cb);
    }

    public static int extractAll(ByteSource src, ArchiveIndex idx, File destRoot, ProgressCb cb)
            throws IOException {
        Map<Integer, List<EntryInfo>> byFolder = new LinkedHashMap<>();
        int totalWanted = 0;
        for (EntryInfo e : idx.entries) {
            if (e.isDir) continue;
            if (Se64FomodParser.normalizeArchiveRel(e.path) == null) continue;
            List<EntryInfo> list = byFolder.get(e.folderIndex);
            if (list == null) {
                list = new ArrayList<>();
                byFolder.put(e.folderIndex, list);
            }
            list.add(e);
            totalWanted++;
        }
        return streamExtractGrouped(src, idx, byFolder, null, destRoot, totalWanted, cb);
    }

    private static int streamExtractGrouped(
            ByteSource src,
            ArchiveIndex idx,
            Map<Integer, List<EntryInfo>> byFolder,
            Map<String, File> exactDestMap,
            File rootDirOrNull,
            int totalWanted,
            ProgressCb cb) throws IOException {
        int extracted = 0;
        byte[] buf = new byte[65536];
        File canonRoot = rootDirOrNull != null ? rootDirOrNull.getCanonicalFile() : null;
        String rootPrefix = canonRoot != null ? (canonRoot.getPath() + File.separator) : "";

        for (Map.Entry<Integer, List<EntryInfo>> kv : byFolder.entrySet()) {
            int fIdx = kv.getKey();
            List<EntryInfo> list = kv.getValue();
            Collections.sort(list, new Comparator<EntryInfo>() {
                @Override public int compare(EntryInfo a, EntryInfo b) {
                    return Long.compare(a.offsetInFolder, b.offsetInFolder);
                }
            });

            if (fIdx < 0) {
                /* 0-byte EmptyFile entries */
                for (EntryInfo e : list) {
                    File dst = resolveExtractDest(e, exactDestMap, canonRoot, rootPrefix);
                    if (dst == null) continue;
                    writeZeroByteAtomic(dst);
                    extracted++;
                    if (cb != null) cb.onProgress(extracted, totalWanted, e.path);
                }
                continue;
            }

            Folder folder = idx.streams.folders.get(fIdx);
            try (InputStream stream = openFolderStream(src, idx.streams, folder)) {
                long cursor = 0;
                for (EntryInfo e : list) {
                    if (e.offsetInFolder > cursor) {
                        skipExact(stream, e.offsetInFolder - cursor);
                        cursor = e.offsetInFolder;
                    }
                    File dst = resolveExtractDest(e, exactDestMap, canonRoot, rootPrefix);
                    if (dst == null) {
                        skipExact(stream, e.size);
                        cursor += e.size;
                        continue;
                    }
                    File parent = dst.getParentFile();
                    if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                        throw new IOException("Kann Verzeichnis nicht erstellen: " + parent);
                    }
                    File part = new File(parent, dst.getName() + ".part");
                    CRC32 crc = new CRC32();
                    try (FileOutputStream fos = new FileOutputStream(part)) {
                        long left = e.size;
                        while (left > 0) {
                            int r = stream.read(buf, 0, (int) Math.min(buf.length, left));
                            if (r <= 0) throw new EOFException("7z-Stream endete vorzeitig bei " + e.path);
                            fos.write(buf, 0, r);
                            crc.update(buf, 0, r);
                            left -= r;
                            cursor += r;
                        }
                    } catch (IOException ex) {
                        part.delete();
                        throw ex;
                    }
                    if (e.hasCrc && (int) crc.getValue() != (int) e.crc32) {
                        part.delete();
                        throw new IOException(String.format(Locale.US,
                                "CRC32-Fehler in 7z f\u00FCr %s (got %08x want %08x)",
                                e.path, (int) crc.getValue(), (int) e.crc32));
                    }
                    if (!part.renameTo(dst)) {
                        if (dst.exists()) dst.delete();
                        if (!part.renameTo(dst)) {
                            part.delete();
                            throw new IOException("Umbenennen fehlgeschlagen: " + dst);
                        }
                    }
                    extracted++;
                    if (cb != null) cb.onProgress(extracted, totalWanted, e.path);
                }
            }
        }
        return extracted;
    }

    private static File resolveExtractDest(
            EntryInfo e, Map<String, File> exactDestMap, File canonRoot, String rootPrefix)
            throws IOException {
        if (exactDestMap != null) {
            return exactDestMap.get(e.path.toLowerCase(Locale.ROOT));
        }
        String norm = Se64FomodParser.normalizeArchiveRel(e.path);
        if (norm == null || canonRoot == null) return null;
        File dst = new File(canonRoot, norm).getCanonicalFile();
        return dst.getPath().startsWith(rootPrefix) ? dst : null;
    }

    private static void writeZeroByteAtomic(File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Kann Verzeichnis nicht erstellen: " + parent);
        }
        File part = new File(parent, dst.getName() + ".part");
        new FileOutputStream(part).close();
        if (!part.renameTo(dst)) {
            if (dst.exists()) dst.delete();
            part.renameTo(dst);
        }
    }

    /* ==================== RAR4 & RAR5 Header Scanners / Extractors ==================== */

    private static final class Rar5Cursor {
        final byte[] b;
        final int limit;
        int pos;

        Rar5Cursor(byte[] b, int pos, int limit) {
            this.b = b;
            this.pos = pos;
            this.limit = limit;
        }

        long readVint() throws IOException {
            long val = 0;
            int shift = 0;
            for (int i = 0; i < 10; i++) {
                if (pos >= limit) throw new EOFException("RAR5-Header abgeschnitten");
                int c = b[pos++] & 0xFF;
                val |= ((long) (c & 0x7F)) << shift;
                if ((c & 0x80) == 0) return val;
                shift += 7;
            }
            throw new IOException("RAR5 ungueltige VarInt-Laenge");
        }

        void skip(int n) throws IOException {
            if (n < 0 || pos + n > limit) throw new EOFException("RAR5-Feld abgeschnitten");
            pos += n;
        }
    }

    public static RarInspection inspectRar4(ByteSource src) throws IOException {
        RarInspection rep = new RarInspection();
        long sz = src.size();
        if (sz < 14) return rep;
        byte[] sig = new byte[8];
        src.readFully(0, sig, 0, 8);
        if (startsWith(sig, MAGIC_RAR5)) {
            inspectRar5(src, rep);
            return rep;
        }
        if (!startsWith(sig, MAGIC_RAR4)) return rep;
        rep.isRar4 = true;
        rep.allStored = true;
        boolean allSupported = true;
        boolean archiveSolid = false;

        long pos = 7;
        byte[] head = new byte[32];
        byte[] firstByte = new byte[1];
        while (pos + 7 <= sz) {
            src.readFully(pos, head, 0, 7);
            int hType = head[2] & 0xFF;
            int hFlags = u16le(head, 3);
            int hSize = u16le(head, 5);
            if (hSize < 7 || pos + hSize > sz) break;
            if (hType == 0x73) {
                if ((hFlags & 0x0008) != 0) archiveSolid = true;
                if ((hFlags & 0x0080) != 0) allSupported = false;
            }
            long addSize = 0;
            if ((hFlags & 0x8000) != 0 || hType == 0x74) {
                if (pos + 11 > sz) break;
                byte[] szBuf = new byte[4];
                src.readFully(pos + 7, szBuf, 0, 4);
                addSize = u32le(szBuf, 0);
            }
            if (hType == 0x74 && hSize >= 32) {
                byte[] fh = new byte[Math.min(hSize, 4096)];
                src.readFully(pos, fh, 0, fh.length);
                int fFlags = u16le(fh, 3);
                long packSize = addSize;
                long unpSize = u32le(fh, 11);
                if ((fFlags & 0x0100) != 0 && fh.length >= 40) {
                    packSize |= ((u32le(fh, 32)) << 32);
                    unpSize |= ((u32le(fh, 36)) << 32);
                }
                int unpVer = fh[24] & 0xFF;
                int method = fh[25] & 0xFF;
                int nameLen = u16le(fh, 26);
                int nameOff = ((fFlags & 0x0100) != 0) ? 40 : 32;
                boolean isDir = (fFlags & 0xE0) == 0xE0;
                if (nameOff + nameLen <= fh.length && nameLen > 0) {
                    String rawName = decodeRarName(fh, nameOff, nameLen, (fFlags & 0x0200) != 0);
                    String norm = Se64FomodParser.normalizeArchiveRel(rawName);
                    if (norm != null && !isDir) {
                        if (method != 0x30) rep.allStored = false;
                        boolean encrypted = (fFlags & 0x04) != 0;
                        boolean solidCont = (fFlags & 0x10) != 0;
                        boolean entrySupported;
                        if (encrypted || solidCont || archiveSolid) {
                            entrySupported = false;
                        } else if (method == 0x30) {
                            entrySupported = true;
                        } else if (unpSize == 0 && packSize == 0) {
                            entrySupported = true;
                        } else if (unpVer == 29 && method >= 0x31 && method <= 0x35
                                && packSize > 0 && pos + hSize < sz) {
                            src.readFully(pos + hSize, firstByte, 0, 1);
                            entrySupported = (firstByte[0] & 0x80) == 0;
                        } else {
                            entrySupported = false;
                        }
                        if (!entrySupported) allSupported = false;
                        rep.entries.add(norm);
                        rep.dataOffsets.add(pos + hSize);
                        rep.dataSizes.add(packSize);
                        rep.unpackedSizes.add(unpSize);
                        rep.fileCrcs.add(u32le(fh, 16));
                        rep.hasCrcs.add(true);
                        rep.methods.add(method);
                        rep.unpVers.add(unpVer);
                        rep.fileFlags.add(fFlags);
                        rep.dictSizes.add(0x400000);
                    }
                }
                pos += hSize + packSize;
            } else {
                pos += hSize + addSize;
            }
            if (hType == 0x7B) break;
        }
        rep.allSupportedLz29 = allSupported && !rep.entries.isEmpty();
        return rep;
    }

    private static void inspectRar5(ByteSource src, RarInspection rep) throws IOException {
        rep.isRar5 = true;
        rep.allStored = true;
        boolean allSupported = true;
        long sz = src.size();
        long pos = 8;

        while (pos + 7 <= sz) {
            int probeLen = (int) Math.min(4096L, sz - pos);
            byte[] probe = new byte[probeLen];
            src.readFully(pos, probe, 0, probeLen);

            int off = 4; // skip 4-byte HeaderCRC32
            long hsz = 0;
            int shift = 0;
            int hszVintLen = 0;
            boolean doneVint = false;
            while (off < probeLen && hszVintLen < 10) {
                int b = probe[off++] & 0xFF;
                hszVintLen++;
                hsz |= ((long) (b & 0x7F)) << shift;
                if ((b & 0x80) == 0) {
                    doneVint = true;
                    break;
                }
                shift += 7;
            }
            if (!doneVint || hsz <= 0 || hsz > 16L * 1024 * 1024) break;
            long totalHdrLong = 4L + hszVintLen + hsz;
            if (pos + totalHdrLong > sz) break;

            int totalHdr = (int) totalHdrLong;
            byte[] hdr;
            if (totalHdr <= probeLen) {
                hdr = probe;
            } else {
                hdr = new byte[totalHdr];
                src.readFully(pos, hdr, 0, totalHdr);
            }

            int bodyStart = 4 + hszVintLen;
            Rar5Cursor c = new Rar5Cursor(hdr, bodyStart, totalHdr);
            long hType = c.readVint();
            long hFlags = c.readVint();
            long extraSize = (hFlags & 1L) != 0 ? c.readVint() : 0L;
            long dataSize = (hFlags & 2L) != 0 ? c.readVint() : 0L;
            long headerEnd = pos + totalHdr;

            if (hType == 4L) {
                /* Encrypted archive header (HEAD_CRYPT) */
                allSupported = false;
                break;
            }
            if (hType == 2L) {
                long fFlags = c.readVint();
                long unpSize = c.readVint();
                c.readVint(); // attributes
                if ((fFlags & 2L) != 0) c.skip(4); // mtime
                boolean hasCrc = (fFlags & 4L) != 0;
                long fileCrc = hasCrc ? u32le(hdr, c.pos) : 0L;
                if (hasCrc) c.skip(4);
                long compInfo = c.readVint();
                c.readVint(); // hostOS
                int dataLim = (extraSize > 0 && extraSize <= totalHdr - bodyStart)
                        ? totalHdr - (int) extraSize : totalHdr;
                int nameLen = (int) Math.max(0L, Math.min(c.readVint(), dataLim - c.pos));
                String rawName = new String(hdr, c.pos, nameLen, StandardCharsets.UTF_8);

                boolean encrypted = false;
                if (extraSize > 0 && extraSize <= totalHdr - bodyStart) {
                    Rar5Cursor ec = new Rar5Cursor(hdr, dataLim, totalHdr);
                    while (ec.pos < totalHdr) {
                        long recSize = ec.readVint();
                        if (recSize <= 0) break;
                        int recEnd = (int) Math.min(totalHdr, (long) ec.pos + recSize);
                        long recType = ec.readVint();
                        if (recType == 1L) encrypted = true;
                        ec.pos = recEnd;
                    }
                }

                boolean isDir = (fFlags & 1L) != 0;
                boolean unpUnknown = (fFlags & 8L) != 0;
                String norm = Se64FomodParser.normalizeArchiveRel(rawName);
                if (norm != null && !isDir) {
                    int ver = (int) (compInfo & 0x3FL);
                    boolean solid = (compInfo & 0x40L) != 0;
                    int method = (int) ((compInfo >>> 7) & 0x7L);
                    int dictBits = (int) ((compInfo >>> 10) & 0xFL);
                    long dictSize = (ver == 0 && dictBits <= 15) ? (0x20000L << dictBits) : (MAX_DICT_ALLOC + 1L);
                    boolean split = (hFlags & 0x18L) != 0;
                    if (method != 0) rep.allStored = false;
                    boolean entrySupported = !encrypted && !solid && !split && !unpUnknown
                            && (method == 0
                                || (unpSize == 0 && dataSize == 0)
                                || (ver == 0 && method >= 1 && method <= 5
                                    && dictSize <= MAX_DICT_ALLOC && dataSize > 0));
                    if (!entrySupported) allSupported = false;
                    rep.entries.add(norm);
                    rep.dataOffsets.add(headerEnd);
                    rep.dataSizes.add(dataSize);
                    rep.unpackedSizes.add(unpSize);
                    rep.fileCrcs.add(fileCrc);
                    rep.hasCrcs.add(hasCrc);
                    rep.methods.add(method);
                    rep.unpVers.add(ver);
                    rep.fileFlags.add((int) fFlags);
                    rep.dictSizes.add((int) Math.min(dictSize, MAX_DICT_ALLOC));
                }
            }
            long nextPos = headerEnd + dataSize;
            if (nextPos <= pos) break;
            pos = nextPos;
            if (hType == 5L) break;
        }
        rep.allSupportedLz29 = allSupported && !rep.entries.isEmpty();
    }

    public static byte[] readRar4EntryBytes(
            ByteSource src, RarInspection rar, int entryIndex, int maxBytes) throws IOException {
        if (rar == null || (!rar.isRar4 && !rar.isRar5) || entryIndex < 0 || entryIndex >= rar.entries.size()) {
            throw new IOException("Ungueltiger RAR-Eintrag");
        }
        String rel = rar.entries.get(entryIndex);
        long unpSize = rar.unpackedSizes.get(entryIndex);
        if (unpSize < 0 || unpSize > maxBytes) {
            throw new IOException("RAR-Eintrag zu gross (" + unpSize + " B > " + maxBytes + "): " + rel);
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream((int) unpSize);
        extractSingleRar4Entry(src, rar, entryIndex, baos);
        return baos.toByteArray();
    }

    public static int extractRar4(ByteSource src, RarInspection rar, File destRoot) throws IOException {
        if (rar == null || (!rar.isRar4 && !rar.isRar5) || !rar.allSupportedLz29) {
            throw new IOException("RAR verwendet nicht unterstuetzte Kompression/Verschluesselung; bitte vorher entpacken.");
        }
        File canonRoot = destRoot.getCanonicalFile();
        String rootPrefix = canonRoot.getPath() + File.separator;
        int count = 0;
        for (int i = 0; i < rar.entries.size(); i++) {
            String rel = rar.entries.get(i);
            File dst = new File(canonRoot, rel).getCanonicalFile();
            if (!dst.getPath().startsWith(rootPrefix)) continue;
            File parent = dst.getParentFile();
            if (parent != null) parent.mkdirs();
            try (FileOutputStream fos = new FileOutputStream(dst)) {
                extractSingleRar4Entry(src, rar, i, fos);
            } catch (IOException e) {
                dst.delete();
                throw e;
            }
            count++;
        }
        return count;
    }

    public static int extractStoredRar4(ByteSource src, RarInspection rar, File destRoot) throws IOException {
        return extractRar4(src, rar, destRoot);
    }

    private static void extractSingleRar4Entry(
            ByteSource src, RarInspection rar, int i, java.io.OutputStream out) throws IOException {
        String rel = rar.entries.get(i);
        long packSize = rar.dataSizes.get(i);
        long unpSize = rar.unpackedSizes.get(i);
        long off = rar.dataOffsets.get(i);
        int method = rar.methods.get(i);
        int unpVer = rar.unpVers.get(i);
        int flags = rar.fileFlags.get(i);
        long wantCrc = rar.fileCrcs.get(i);
        boolean hasCrc = i >= rar.hasCrcs.size() || rar.hasCrcs.get(i);
        CRC32 crc = new CRC32();

        if (rar.isRar5) {
            if (unpSize == 0) {
                // empty file
            } else if (method == 0) {
                copySliceWithCrc(src, off, packSize, out, crc, rel);
            } else if (unpVer == 0 && method >= 1 && method <= 5) {
                int dictSize = i < rar.dictSizes.size() ? rar.dictSizes.get(i) : 0x400000;
                try (InputStream in = src.openSlice(off, packSize)) {
                    new Rar5LzDecoder(in, dictSize).decompress(unpSize, out, crc);
                }
            } else {
                throw new IOException("RAR5-Methode nicht unterstuetzt (ver=" + unpVer
                        + ", method=" + method + "): " + rel);
            }
        } else {
            if ((flags & 0x04) != 0) throw new IOException("RAR4 verschluesselt: " + rel);
            if ((flags & 0x10) != 0) throw new IOException("RAR4 Solid-Stream nicht unterstuetzt: " + rel);
            if (unpSize == 0) {
                // empty file
            } else if (method == 0x30) {
                copySliceWithCrc(src, off, packSize, out, crc, rel);
            } else if (unpVer == 29 && method >= 0x31 && method <= 0x35) {
                try (InputStream in = src.openSlice(off, packSize)) {
                    new Rar29LzDecoder(in).decompress(unpSize, out, crc);
                }
            } else {
                throw new IOException("RAR4-Methode nicht unterstuetzt (ver=" + unpVer
                        + ", method=0x" + Integer.toHexString(method) + "): " + rel);
            }
        }
        if (hasCrc && (int) crc.getValue() != (int) wantCrc) {
            throw new IOException(String.format(Locale.US,
                    "RAR CRC-Fehler bei %s (got %08x want %08x)", rel, (int) crc.getValue(), (int) wantCrc));
        }
    }

    private static void copySliceWithCrc(
            ByteSource src, long off, long packSize, java.io.OutputStream out, CRC32 crc, String rel)
            throws IOException {
        byte[] buf = new byte[65536];
        long left = packSize;
        try (InputStream in = src.openSlice(off, packSize)) {
            while (left > 0) {
                int r = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (r <= 0) throw new EOFException("RAR EOF bei " + rel);
                out.write(buf, 0, r);
                crc.update(buf, 0, r);
                left -= r;
            }
        }
    }

    private static void writeRarCircularRange(
            byte[] window, int winMask, java.io.OutputStream out, CRC32 crc, long from, long to)
            throws IOException {
        int winSize = window.length;
        while (from < to) {
            int off = (int) (from & winMask);
            int chunk = (int) Math.min(to - from, winSize - off);
            out.write(window, off, chunk);
            crc.update(window, off, chunk);
            from += chunk;
        }
    }

    private static byte[] applyRarE8E9Filter(byte[] src, long fileOffset, boolean allowE9) {
        byte[] out = src.clone();
        int fileSize = 0x1000000;
        byte cmpByte2 = allowE9 ? (byte) 0xE9 : (byte) 0xE8;
        int curPos = 0;
        int end = out.length - 4;
        while (curPos < end) {
            byte curByte = out[curPos++];
            if (curByte == (byte) 0xE8 || curByte == cmpByte2) {
                long offset = curPos + fileOffset;
                int addr = (out[curPos] & 0xFF)
                        | ((out[curPos + 1] & 0xFF) << 8)
                        | ((out[curPos + 2] & 0xFF) << 16)
                        | ((out[curPos + 3] & 0xFF) << 24);
                if (addr < 0) {
                    if (addr + offset >= 0) {
                        addr += fileSize;
                        out[curPos] = (byte) addr;
                        out[curPos + 1] = (byte) (addr >>> 8);
                        out[curPos + 2] = (byte) (addr >>> 16);
                        out[curPos + 3] = (byte) (addr >>> 24);
                    }
                } else if (addr < fileSize) {
                    addr -= (int) offset;
                    out[curPos] = (byte) addr;
                    out[curPos + 1] = (byte) (addr >>> 8);
                    out[curPos + 2] = (byte) (addr >>> 16);
                    out[curPos + 3] = (byte) (addr >>> 24);
                }
                curPos += 4;
            }
        }
        return out;
    }

    private static byte[] applyRarDeltaFilter(byte[] src, int channels) {
        int dataSize = src.length;
        if (channels <= 0 || channels > 256 || channels > dataSize) return src;
        byte[] dst = new byte[dataSize];
        int srcPos = 0;
        for (int ch = 0; ch < channels; ch++) {
            int prev = 0;
            for (int dp = ch; dp < dataSize; dp += channels) {
                prev = (prev - (src[srcPos++] & 0xFF)) & 0xFF;
                dst[dp] = (byte) prev;
            }
        }
        return dst;
    }

    /** Pure-Java UnRAR 2.9 LZ-Huffman decoder (4 MiB circular window, methods 0x31..0x35). */
    private static final class Rar29LzDecoder {
        private static final int WIN_SIZE = 0x400000;
        private static final int WIN_MASK = WIN_SIZE - 1;
        private static final int NC = 299;
        private static final int DC = 60;
        private static final int LDC = 17;
        private static final int RC = 28;
        private static final int HUFF_TABLE_SIZE = NC + DC + LDC + RC;
        private static final int BC = 20;

        private static final int[] L_DECODE = {
                0, 1, 2, 3, 4, 5, 6, 7, 8, 10, 12, 14, 16, 20,
                24, 28, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224
        };
        private static final int[] L_BITS = {
                0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2,
                2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5
        };
        private static final int[] SD_DECODE = {0, 4, 8, 16, 32, 64, 128, 192};
        private static final int[] SD_BITS = {2, 2, 3, 4, 5, 6, 6, 6};
        private static final int[] D_DECODE = new int[DC];
        private static final int[] D_BITS = new int[DC];

        static {
            int[] counts = {4, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 14, 0, 12};
            int dist = 0;
            int slot = 0;
            for (int bits = 0; bits < counts.length; bits++) {
                int step = 1 << bits;
                for (int i = 0; i < counts[bits]; i++, slot++, dist += step) {
                    D_DECODE[slot] = dist;
                    D_BITS[slot] = bits;
                }
            }
        }

        private static final class HuffTable {
            final int[] count;
            final int[] firstCode;
            final int[] firstIdx;
            final int[] symbols;

            private HuffTable(int[] count, int[] firstCode, int[] firstIdx, int[] symbols) {
                this.count = count;
                this.firstCode = firstCode;
                this.firstIdx = firstIdx;
                this.symbols = symbols;
            }

            static HuffTable build(int[] lengths, int numSyms) {
                int[] count = new int[16];
                for (int i = 0; i < numSyms; i++) {
                    int l = lengths[i];
                    if (l > 0 && l <= 15) count[l]++;
                }
                int[] firstCode = new int[16];
                int[] firstIdx = new int[16];
                int[] nextPos = new int[16];
                int code = 0;
                int total = 0;
                for (int len = 1; len <= 15; len++) {
                    firstCode[len] = code;
                    firstIdx[len] = total;
                    nextPos[len] = total;
                    total += count[len];
                    code = (code + count[len]) << 1;
                }
                int[] symbols = new int[total];
                for (int i = 0; i < numSyms; i++) {
                    int l = lengths[i];
                    if (l > 0 && l <= 15) {
                        symbols[nextPos[l]++] = i;
                    }
                }
                return new HuffTable(count, firstCode, firstIdx, symbols);
            }
        }

        private final InputStream in;
        private long bitBuf;
        private int bitCnt;
        private final int[] oldTable = new int[HUFF_TABLE_SIZE];
        private HuffTable ldTable;
        private HuffTable ddTable;
        private HuffTable lddTable;
        private HuffTable rdTable;
        private final byte[] window = new byte[WIN_SIZE];
        private long written;
        private long flushed;
        private final int[] oldDist = new int[4];
        private int lastDist;
        private int lastLength;
        private int lowDistRepCount;
        private int prevLowDist;
        private final List<FilterDef> filterDefs = new ArrayList<>();
        private final List<Integer> oldFilterLens = new ArrayList<>();
        private final ArrayDeque<FilterInst> pendingFilters = new ArrayDeque<>();
        private int lastFilter;

        private enum StdFilter { NONE, E8, E8E9, ITANIUM, DELTA, RGB, AUDIO, UPCASE }

        private static final class FilterDef {
            StdFilter type = StdFilter.NONE;
            int execCount;
        }

        private static final class FilterInst {
            FilterDef def;
            long blockStart;
            int blockLength;
            final int[] initR = new int[7];
        }

        private static final class VmBitBuf {
            final byte[] data;
            int bitPos;

            VmBitBuf(byte[] data) {
                this.data = data;
            }

            int fgetbits() {
                int bi = bitPos >>> 3;
                int sh = bitPos & 7;
                int b0 = bi < data.length ? (data[bi] & 0xFF) : 0;
                int b1 = bi + 1 < data.length ? (data[bi + 1] & 0xFF) : 0;
                int b2 = bi + 2 < data.length ? (data[bi + 2] & 0xFF) : 0;
                int v = (b0 << 16) | (b1 << 8) | b2;
                return (v >>> (8 - sh)) & 0xFFFF;
            }

            void faddbits(int n) {
                bitPos += n;
            }

            int readVmData() {
                int d = fgetbits();
                switch (d & 0xc000) {
                    case 0:
                        faddbits(6);
                        return (d >>> 10) & 0xf;
                    case 0x4000:
                        if ((d & 0x3c00) == 0) {
                            d = 0xffffff00 | ((d >>> 2) & 0xff);
                            faddbits(14);
                        } else {
                            d = (d >>> 6) & 0xff;
                            faddbits(10);
                        }
                        return d;
                    case 0x8000:
                        faddbits(2);
                        d = fgetbits();
                        faddbits(16);
                        return d;
                    default:
                        faddbits(2);
                        int hi = fgetbits();
                        faddbits(16);
                        int lo = fgetbits();
                        faddbits(16);
                        return (hi << 16) | lo;
                }
            }
        }

        private static StdFilter identifyFilter(byte[] code) {
            CRC32 c = new CRC32();
            c.update(code);
            int crc = (int) c.getValue();
            int len = code.length;
            if (len == 53 && crc == 0xad576887) return StdFilter.E8;
            if (len == 57 && crc == 0x3cd7e57e) return StdFilter.E8E9;
            if (len == 120 && crc == 0x3769893f) return StdFilter.ITANIUM;
            if (len == 29 && crc == 0x0e06077d) return StdFilter.DELTA;
            if (len == 149 && crc == 0x1c2c5dc8) return StdFilter.RGB;
            if (len == 216 && crc == 0xbc85e701) return StdFilter.AUDIO;
            if (len == 40 && crc == 0x46b9c560) return StdFilter.UPCASE;
            return StdFilter.NONE;
        }

        private static byte[] execStandardFilter(FilterInst fi, byte[] src, long fileOffset)
                throws IOException {
            int dataSize = src.length;
            switch (fi.def.type) {
                case E8:
                    return applyRarE8E9Filter(src, fileOffset, false);
                case E8E9:
                    return applyRarE8E9Filter(src, fileOffset, true);
                case DELTA:
                    return applyRarDeltaFilter(src, fi.initR[0]);
                case AUDIO: {
                    int channels = fi.initR[0];
                    if (channels <= 0 || channels > 256 || channels > dataSize) return src;
                    byte[] dst = new byte[dataSize];
                    int srcPos = 0;
                    for (int curChannel = 0; curChannel < channels; curChannel++) {
                        int prevByte = 0;
                        int prevDelta = 0;
                        int[] dif = new int[7];
                        int d1 = 0;
                        int d2 = 0;
                        int d3;
                        int k1 = 0;
                        int k2 = 0;
                        int k3 = 0;
                        for (int i = curChannel, byteCount = 0; i < dataSize; i += channels, byteCount++) {
                            d3 = d2;
                            d2 = prevDelta - d1;
                            d1 = prevDelta;
                            int predicted = 8 * prevByte + k1 * d1 + k2 * d2 + k3 * d3;
                            predicted = (predicted >>> 3) & 0xFF;
                            int curByte = src[srcPos++] & 0xFF;
                            predicted = (predicted - curByte) & 0xFF;
                            dst[i] = (byte) predicted;
                            prevDelta = (byte) (predicted - prevByte);
                            prevByte = predicted;
                            int d = ((byte) curByte) << 3;
                            dif[0] += Math.abs(d);
                            dif[1] += Math.abs(d - d1);
                            dif[2] += Math.abs(d + d1);
                            dif[3] += Math.abs(d - d2);
                            dif[4] += Math.abs(d + d2);
                            dif[5] += Math.abs(d - d3);
                            dif[6] += Math.abs(d + d3);
                            if ((byteCount & 0x1F) == 0) {
                                int minDif = dif[0];
                                int numMinDif = 0;
                                dif[0] = 0;
                                for (int j = 1; j < 7; j++) {
                                    if (dif[j] < minDif) {
                                        minDif = dif[j];
                                        numMinDif = j;
                                    }
                                    dif[j] = 0;
                                }
                                switch (numMinDif) {
                                    case 1: if (k1 >= -16) k1--; break;
                                    case 2: if (k1 < 16) k1++; break;
                                    case 3: if (k2 >= -16) k2--; break;
                                    case 4: if (k2 < 16) k2++; break;
                                    case 5: if (k3 >= -16) k3--; break;
                                    case 6: if (k3 < 16) k3++; break;
                                    default: break;
                                }
                            }
                        }
                    }
                    return dst;
                }
                case RGB: {
                    int width = fi.initR[0] - 3;
                    int posR = fi.initR[1];
                    if (width < 0 || posR < 0 || posR >= 3) return src;
                    byte[] dst = new byte[dataSize];
                    int srcPos = 0;
                    for (int curChannel = 0; curChannel < 3; curChannel++) {
                        int prevByte = 0;
                        for (int i = curChannel; i < dataSize; i += 3) {
                            int predicted;
                            int upperPos = i - width;
                            if (upperPos >= 3) {
                                int upperByte = dst[upperPos] & 0xFF;
                                int upperLeftByte = dst[upperPos - 3] & 0xFF;
                                predicted = prevByte + upperByte - upperLeftByte;
                                int pa = Math.abs(predicted - prevByte);
                                int pb = Math.abs(predicted - upperByte);
                                int pc = Math.abs(predicted - upperLeftByte);
                                if (pa <= pb && pa <= pc) predicted = prevByte;
                                else if (pb <= pc) predicted = upperByte;
                                else predicted = upperLeftByte;
                            } else {
                                predicted = prevByte;
                            }
                            prevByte = (predicted - (src[srcPos++] & 0xFF)) & 0xFF;
                            dst[i] = (byte) prevByte;
                        }
                    }
                    for (int i = posR, border = dataSize - 2; i < border; i += 3) {
                        int g = dst[i + 1] & 0xFF;
                        dst[i] = (byte) ((dst[i] & 0xFF) + g);
                        dst[i + 2] = (byte) ((dst[i + 2] & 0xFF) + g);
                    }
                    return dst;
                }
                default:
                    throw new IOException("RAR4 VM-Filter nicht unterstuetzt: " + fi.def.type);
            }
        }

        Rar29LzDecoder(InputStream in) {
            this.in = in;
        }

        private void alignByte() {
            bitCnt &= ~7;
        }

        private void ensureBits(int n) throws IOException {
            while (bitCnt < n) {
                int b = in.read();
                if (b < 0) b = 0;
                bitBuf = (bitBuf << 8) | b;
                bitCnt += 8;
            }
        }

        private int readBits(int n) throws IOException {
            if (n == 0) return 0;
            ensureBits(n);
            bitCnt -= n;
            return (int) ((bitBuf >>> bitCnt) & ((1L << n) - 1L));
        }

        private int readBit() throws IOException {
            ensureBits(1);
            bitCnt--;
            return (int) ((bitBuf >>> bitCnt) & 1L);
        }

        private int decode(HuffTable t) throws IOException {
            int code = 0;
            for (int len = 1; len <= 15; len++) {
                code = (code << 1) | readBit();
                int cnt = t.count[len];
                int diff = code - t.firstCode[len];
                if (diff >= 0 && diff < cnt) {
                    return t.symbols[t.firstIdx[len] + diff];
                }
            }
            throw new IOException("RAR4 ungueltiger Huffman-Code");
        }

        private void readTables() throws IOException {
            alignByte();
            if (readBit() != 0) {
                throw new IOException("RAR4 PPMd-Block nicht unterstuetzt");
            }
            if (readBit() == 0) {
                Arrays.fill(oldTable, 0);
            }
            int[] bitLengths = new int[BC];
            for (int i = 0; i < BC; i++) {
                int len = readBits(4);
                if (len == 15) {
                    int zeroCount = readBits(4);
                    if (zeroCount == 0) {
                        bitLengths[i] = 15;
                    } else {
                        int zc = zeroCount + 2;
                        while (zc-- > 0 && i < BC) bitLengths[i++] = 0;
                        i--;
                    }
                } else {
                    bitLengths[i] = len;
                }
            }
            HuffTable bd = HuffTable.build(bitLengths, BC);
            int[] table = new int[HUFF_TABLE_SIZE];
            for (int i = 0; i < HUFF_TABLE_SIZE; ) {
                int num = decode(bd);
                if (num < 16) {
                    table[i] = (num + oldTable[i]) & 0xF;
                    i++;
                } else if (num < 18) {
                    if (i == 0) throw new IOException("RAR4 ungueltige Tabellenwiederholung");
                    int n = (num == 16) ? (readBits(3) + 3) : (readBits(7) + 11);
                    int prev = table[i - 1];
                    while (n-- > 0 && i < HUFF_TABLE_SIZE) table[i++] = prev;
                } else {
                    int n = (num == 18) ? (readBits(3) + 3) : (readBits(7) + 11);
                    while (n-- > 0 && i < HUFF_TABLE_SIZE) table[i++] = 0;
                }
            }
            System.arraycopy(table, 0, oldTable, 0, HUFF_TABLE_SIZE);
            ldTable = HuffTable.build(Arrays.copyOfRange(table, 0, NC), NC);
            ddTable = HuffTable.build(Arrays.copyOfRange(table, NC, NC + DC), DC);
            lddTable = HuffTable.build(Arrays.copyOfRange(table, NC + DC, NC + DC + LDC), LDC);
            rdTable = HuffTable.build(Arrays.copyOfRange(table, NC + DC + LDC, HUFF_TABLE_SIZE), RC);
            lowDistRepCount = 0;
        }

        private void pushOldDist(int dist) {
            oldDist[3] = oldDist[2];
            oldDist[2] = oldDist[1];
            oldDist[1] = oldDist[0];
            oldDist[0] = dist;
        }

        private int pullOldDist(int idx) {
            int d = oldDist[idx];
            for (int i = idx; i > 0; i--) {
                oldDist[i] = oldDist[i - 1];
            }
            oldDist[0] = d;
            return d;
        }

        private void readVmCode() throws IOException {
            int firstByte = readBits(8);
            int vmLen = (firstByte & 7) + 1;
            if (vmLen == 7) vmLen = readBits(8) + 7;
            else if (vmLen == 8) vmLen = readBits(16);
            if (vmLen <= 0) {
                throw new IOException("RAR4 ungueltige VM-Filterlaenge: " + vmLen);
            }
            byte[] vmCode = new byte[vmLen];
            for (int k = 0; k < vmLen; k++) {
                vmCode[k] = (byte) readBits(8);
            }
            VmBitBuf inp = new VmBitBuf(vmCode);
            int filtPos;
            if ((firstByte & 0x80) != 0) {
                filtPos = inp.readVmData();
                if (filtPos == 0) {
                    filterDefs.clear();
                    oldFilterLens.clear();
                    lastFilter = 0;
                } else {
                    filtPos--;
                }
            } else {
                filtPos = lastFilter;
            }
            if (filtPos < 0 || filtPos > filterDefs.size() || filtPos > 1024) {
                throw new IOException("RAR4 ungueltiger VM-Filterindex: " + filtPos);
            }
            lastFilter = filtPos;
            boolean newFilter = (filtPos == filterDefs.size());
            FilterDef def;
            if (newFilter) {
                def = new FilterDef();
                filterDefs.add(def);
                oldFilterLens.add(0);
            } else {
                def = filterDefs.get(filtPos);
            }
            int blockStartOff = inp.readVmData();
            if ((firstByte & 0x40) != 0) blockStartOff += 258;
            int blockLen = ((firstByte & 0x20) != 0) ? inp.readVmData() : oldFilterLens.get(filtPos);
            if (blockLen < 0 || blockLen > WIN_SIZE) {
                throw new IOException("RAR4 ungueltige VM-Blocklaenge: " + blockLen);
            }
            oldFilterLens.set(filtPos, blockLen);
            FilterInst fi = new FilterInst();
            fi.def = def;
            fi.blockStart = written + blockStartOff;
            fi.blockLength = blockLen;
            if ((firstByte & 0x10) != 0) {
                int initMask = inp.fgetbits() >>> 9;
                inp.faddbits(7);
                for (int r = 0; r < 7; r++) {
                    if ((initMask & (1 << r)) != 0) {
                        fi.initR[r] = inp.readVmData();
                    }
                }
            }
            if (newFilter) {
                int codeSize = inp.readVmData();
                if (codeSize <= 0 || codeSize > 65536) {
                    throw new IOException("RAR4 ungueltige VM-Codegroesse: " + codeSize);
                }
                byte[] prg = new byte[codeSize];
                for (int k = 0; k < codeSize; k++) {
                    prg[k] = (byte) (inp.fgetbits() >>> 8);
                    inp.faddbits(8);
                }
                def.type = identifyFilter(prg);
                if (def.type == StdFilter.NONE) {
                    throw new IOException("RAR4 benutzerdefinierter VM-Filter nicht unterstuetzt");
                }
            }
            if ((firstByte & 0x08) != 0) {
                int gSize = inp.readVmData();
                if (gSize < 0 || gSize > 65536) {
                    throw new IOException("RAR4 ungueltige VM-Globalgroesse: " + gSize);
                }
                for (int k = 0; k < gSize; k++) inp.faddbits(8);
            }
            pendingFilters.addLast(fi);
        }

        private void writeWindowRange(java.io.OutputStream out, CRC32 crc, long from, long to)
                throws IOException {
            writeRarCircularRange(window, WIN_MASK, out, crc, from, to);
        }

        private void flushAvailable(java.io.OutputStream out, CRC32 crc, boolean finish)
                throws IOException {
            while (flushed < written) {
                FilterInst head = pendingFilters.peekFirst();
                if (head == null) {
                    writeWindowRange(out, crc, flushed, written);
                    flushed = written;
                    return;
                }
                if (head.blockStart < flushed) {
                    throw new IOException("RAR4 ueberlappender VM-Filter");
                }
                if (head.blockStart > flushed) {
                    long limit = Math.min(head.blockStart, written);
                    writeWindowRange(out, crc, flushed, limit);
                    flushed = limit;
                    if (flushed < head.blockStart) return;
                }
                long blockEnd = head.blockStart + head.blockLength;
                if (blockEnd > written) {
                    if (!finish) return;
                    writeWindowRange(out, crc, flushed, written);
                    flushed = written;
                    return;
                }
                byte[] block = new byte[head.blockLength];
                for (int k = 0; k < head.blockLength; k++) {
                    block[k] = window[(int) ((head.blockStart + k) & WIN_MASK)];
                }
                pendingFilters.removeFirst();
                head.def.execCount++;
                byte[] filtered = execStandardFilter(head, block, head.blockStart);
                while (!pendingFilters.isEmpty()) {
                    FilterInst next = pendingFilters.peekFirst();
                    if (next.blockStart != head.blockStart || next.blockLength != filtered.length) {
                        break;
                    }
                    pendingFilters.removeFirst();
                    next.def.execCount++;
                    filtered = execStandardFilter(next, filtered, head.blockStart);
                }
                out.write(filtered);
                crc.update(filtered);
                flushed = blockEnd;
            }
        }

        private void maybeFlush(java.io.OutputStream out, CRC32 crc) throws IOException {
            if (written - flushed >= WIN_SIZE - 0x40000) {
                flushAvailable(out, crc, false);
                if (written - flushed >= WIN_SIZE - 4096) {
                    throw new IOException("RAR4 Fensterueberlauf bei offenem VM-Filter");
                }
            }
        }

        void decompress(long unpSize, java.io.OutputStream out, CRC32 crc) throws IOException {
            if (unpSize <= 0) return;
            readTables();

            while (written < unpSize) {
                int sym = decode(ldTable);
                if (sym < 256) {
                    window[(int) (written & WIN_MASK)] = (byte) sym;
                    written++;
                    maybeFlush(out, crc);
                    continue;
                }
                if (sym == 256) {
                    int nextBlock = readBit();
                    if (nextBlock == 0) {
                        readBit();
                        break;
                    }
                    readTables();
                    continue;
                }
                if (sym == 257) {
                    readVmCode();
                    continue;
                }

                int length;
                int distance;
                if (sym == 258) {
                    if (lastLength == 0) continue;
                    length = lastLength;
                    distance = lastDist;
                } else if (sym < 263) {
                    distance = pullOldDist(sym - 259);
                    int lenNum = decode(rdTable);
                    length = L_DECODE[lenNum] + 2 + readBits(L_BITS[lenNum]);
                    lastLength = length;
                    lastDist = distance;
                } else if (sym < 271) {
                    int idx = sym - 263;
                    distance = SD_DECODE[idx] + 1 + readBits(SD_BITS[idx]);
                    pushOldDist(distance);
                    length = 2;
                    lastLength = 2;
                    lastDist = distance;
                } else {
                    int lenIdx = sym - 271;
                    length = L_DECODE[lenIdx] + 3 + readBits(L_BITS[lenIdx]);
                    int distNum = decode(ddTable);
                    distance = D_DECODE[distNum] + 1;
                    int bits = D_BITS[distNum];
                    if (bits >= 4) {
                        if (bits > 4) {
                            distance += readBits(bits - 4) << 4;
                        }
                        if (lowDistRepCount > 0) {
                            lowDistRepCount--;
                            distance += prevLowDist;
                        } else {
                            int lowDist = decode(lddTable);
                            if (lowDist == 16) {
                                lowDistRepCount = 15;
                                distance += prevLowDist;
                            } else {
                                distance += lowDist;
                                prevLowDist = lowDist;
                            }
                        }
                    } else if (bits > 0) {
                        distance += readBits(bits);
                    }
                    if (distance >= 0x2000) {
                        length++;
                        if (distance >= 0x40000) length++;
                    }
                    pushOldDist(distance);
                    lastLength = length;
                    lastDist = distance;
                }

                long left = Math.min(length, unpSize - written);
                long srcPos = written - distance;
                while (left > 0) {
                    byte b = srcPos >= 0 ? window[(int) (srcPos & WIN_MASK)] : 0;
                    window[(int) (written & WIN_MASK)] = b;
                    written++;
                    srcPos++;
                    left--;
                }
                maybeFlush(out, crc);
            }
            flushAvailable(out, crc, true);
        }
    }

    /** Pure-Java streaming RAR5 (ver=0, methods 1..5) LZ-Huffman + block-filter decoder. */
    private static final class Rar5LzDecoder {
        private static final int NC = 306;
        private static final int DC = 64;
        private static final int LDC = 16;
        private static final int RC = 44;
        private static final int HUFF_TOTAL = NC + DC + LDC + RC;
        private static final int BC = 20;

        private static final int FILTER_DELTA = 0;
        private static final int FILTER_E8 = 1;
        private static final int FILTER_E8E9 = 2;
        private static final int FILTER_ARM = 3;

        private static final class FilterInst {
            long blockStart;
            int blockLength;
            int type;
            int channels;
        }

        private final InputStream in;
        private final byte[] ioBuf = new byte[16384];
        private int ioPos;
        private int ioLen;
        private long bitBuf;
        private int bitCnt;
        private long bitsConsumed;

        private final byte[] window;
        private final int winSize;
        private final int winMask;
        private long written;
        private long flushed;
        private final long[] oldDist = new long[4];
        private int lastLength;
        private Rar29LzDecoder.HuffTable ldTable;
        private Rar29LzDecoder.HuffTable ddTable;
        private Rar29LzDecoder.HuffTable lddTable;
        private Rar29LzDecoder.HuffTable rdTable;
        private final ArrayDeque<FilterInst> pendingFilters = new ArrayDeque<>();

        Rar5LzDecoder(InputStream in, int dictSize) {
            this.in = in;
            int ws = Math.max(dictSize, 0x400000);
            this.winSize = ws;
            this.winMask = ws - 1;
            this.window = new byte[ws];
        }

        private int readNextByte() throws IOException {
            if (ioPos >= ioLen) {
                ioLen = in.read(ioBuf);
                ioPos = 0;
                if (ioLen <= 0) return 0;
            }
            return ioBuf[ioPos++] & 0xFF;
        }

        private void ensureBits(int n) throws IOException {
            while (bitCnt < n) {
                bitBuf = (bitBuf << 8) | readNextByte();
                bitCnt += 8;
            }
        }

        private int readBits(int n) throws IOException {
            if (n == 0) return 0;
            ensureBits(n);
            bitCnt -= n;
            bitsConsumed += n;
            return (int) ((bitBuf >>> bitCnt) & ((1L << n) - 1L));
        }

        private int readByteAligned() throws IOException {
            int rem = bitCnt & 7;
            if (rem != 0) {
                bitCnt -= rem;
                bitsConsumed += rem;
            }
            return readBits(8);
        }

        private int decode(Rar29LzDecoder.HuffTable t) throws IOException {
            int code = 0;
            for (int len = 1; len <= 15; len++) {
                code = (code << 1) | readBits(1);
                int cnt = t.count[len];
                int diff = code - t.firstCode[len];
                if (diff >= 0 && diff < cnt) {
                    return t.symbols[t.firstIdx[len] + diff];
                }
            }
            throw new IOException("RAR5 ungueltiger Huffman-Code");
        }

        private void readTables() throws IOException {
            int[] bl = new int[BC];
            for (int i = 0; i < BC; i++) {
                int len = readBits(4);
                if (len == 15) {
                    int zc = readBits(4);
                    if (zc == 0) {
                        bl[i] = 15;
                    } else {
                        int c = zc + 2;
                        while (c-- > 0 && i < BC) bl[i++] = 0;
                        i--;
                    }
                } else {
                    bl[i] = len;
                }
            }
            Rar29LzDecoder.HuffTable bd = Rar29LzDecoder.HuffTable.build(bl, BC);
            int[] tbl = new int[HUFF_TOTAL];
            for (int i = 0; i < HUFF_TOTAL; ) {
                int num = decode(bd);
                if (num < 16) {
                    tbl[i++] = num;
                } else if (num < 18) {
                    if (i == 0) throw new IOException("RAR5 ungueltige Tabellenwiederholung");
                    int n = (num == 16) ? (readBits(3) + 3) : (readBits(7) + 11);
                    int prev = tbl[i - 1];
                    while (n-- > 0 && i < HUFF_TOTAL) tbl[i++] = prev;
                } else {
                    int n = (num == 18) ? (readBits(3) + 3) : (readBits(7) + 11);
                    while (n-- > 0 && i < HUFF_TOTAL) tbl[i++] = 0;
                }
            }
            ldTable = Rar29LzDecoder.HuffTable.build(Arrays.copyOfRange(tbl, 0, NC), NC);
            ddTable = Rar29LzDecoder.HuffTable.build(Arrays.copyOfRange(tbl, NC, NC + DC), DC);
            lddTable = Rar29LzDecoder.HuffTable.build(Arrays.copyOfRange(tbl, NC + DC, NC + DC + LDC), LDC);
            rdTable = Rar29LzDecoder.HuffTable.build(Arrays.copyOfRange(tbl, NC + DC + LDC, HUFF_TOTAL), RC);
        }

        private int slotToLength(int slot) throws IOException {
            int lBits;
            int length = 2;
            if (slot < 8) {
                lBits = 0;
                length += slot;
            } else {
                lBits = (slot >>> 2) - 1;
                length += (4 | (slot & 3)) << lBits;
            }
            if (lBits > 0) length += readBits(lBits);
            return length;
        }

        private int readFilterData() throws IOException {
            int byteCount = readBits(2) + 1;
            int data = 0;
            for (int i = 0; i < byteCount; i++) {
                data |= (readBits(8) << (i * 8));
            }
            return data;
        }

        private static byte[] execFilter(FilterInst fi, byte[] src, long fileOffset) throws IOException {
            switch (fi.type) {
                case FILTER_DELTA:
                    return applyRarDeltaFilter(src, fi.channels);
                case FILTER_E8:
                    return applyRarE8E9Filter(src, fileOffset, false);
                case FILTER_E8E9:
                    return applyRarE8E9Filter(src, fileOffset, true);
                case FILTER_ARM: {
                    byte[] out = src.clone();
                    for (int curPos = 0; curPos + 4 <= out.length; curPos += 4) {
                        if ((out[curPos + 3] & 0xFF) == 0xEB) {
                            int off = (out[curPos] & 0xFF)
                                    | ((out[curPos + 1] & 0xFF) << 8)
                                    | ((out[curPos + 2] & 0xFF) << 16);
                            off -= (int) ((curPos + fileOffset) >>> 2);
                            out[curPos] = (byte) off;
                            out[curPos + 1] = (byte) (off >>> 8);
                            out[curPos + 2] = (byte) (off >>> 16);
                        }
                    }
                    return out;
                }
                default:
                    throw new IOException("RAR5-Filter nicht unterstuetzt: " + fi.type);
            }
        }

        private void flushAvailable(java.io.OutputStream out, CRC32 crc, boolean finish)
                throws IOException {
            while (flushed < written) {
                FilterInst head = pendingFilters.peekFirst();
                if (head == null) {
                    writeRarCircularRange(window, winMask, out, crc, flushed, written);
                    flushed = written;
                    return;
                }
                if (head.blockStart < flushed) {
                    throw new IOException("RAR5 ueberlappender Filter");
                }
                if (head.blockStart > flushed) {
                    long lim = Math.min(head.blockStart, written);
                    writeRarCircularRange(window, winMask, out, crc, flushed, lim);
                    flushed = lim;
                    if (flushed < head.blockStart) return;
                }
                long blockEnd = head.blockStart + head.blockLength;
                if (blockEnd > written) {
                    if (!finish) return;
                    writeRarCircularRange(window, winMask, out, crc, flushed, written);
                    flushed = written;
                    return;
                }
                byte[] block = new byte[head.blockLength];
                for (int k = 0; k < head.blockLength; k++) {
                    block[k] = window[(int) ((head.blockStart + k) & winMask)];
                }
                pendingFilters.removeFirst();
                byte[] filtered = execFilter(head, block, head.blockStart);
                while (!pendingFilters.isEmpty()) {
                    FilterInst next = pendingFilters.peekFirst();
                    if (next.blockStart != head.blockStart || next.blockLength != filtered.length) break;
                    pendingFilters.removeFirst();
                    filtered = execFilter(next, filtered, head.blockStart);
                }
                out.write(filtered);
                crc.update(filtered);
                flushed = blockEnd;
            }
        }

        private void maybeFlush(java.io.OutputStream out, CRC32 crc) throws IOException {
            if (written - flushed >= winSize - 0x40000) {
                flushAvailable(out, crc, false);
                if (written - flushed >= winSize - 4096) {
                    throw new IOException("RAR5 Fensterueberlauf bei offenem Filter");
                }
            }
        }

        private void skipToBit(long targetBit) throws IOException {
            while (bitsConsumed < targetBit) {
                int step = (int) Math.min(24L, targetBit - bitsConsumed);
                readBits(step);
            }
            if (bitsConsumed != targetBit) {
                throw new IOException("RAR5 Blockende ueberschritten");
            }
        }

        void decompress(long unpSize, java.io.OutputStream out, CRC32 crc) throws IOException {
            if (unpSize <= 0) return;
            while (written < unpSize) {
                int bFlags = readByteAligned();
                int bCheck = readByteAligned();
                int byteCount = ((bFlags >>> 3) & 3) + 1;
                if (byteCount == 4) {
                    throw new IOException("RAR5 ungueltige Blockheader-Laenge");
                }
                int blockSize = 0;
                int xor = 0x5A ^ bFlags;
                for (int i = 0; i < byteCount; i++) {
                    int b = readByteAligned();
                    blockSize |= (b << (i * 8));
                    xor ^= b;
                }
                if ((xor & 0xFF) != bCheck) {
                    throw new IOException("RAR5 Blockheader-Pruefsumme falsch");
                }
                if (blockSize <= 0 || blockSize > 0x4000000) {
                    throw new IOException("RAR5 ungueltige Blockgroesse: " + blockSize);
                }
                int lastBits = (bFlags & 7) + 1;
                boolean lastBlock = (bFlags & 0x40) != 0;
                boolean tablePresent = (bFlags & 0x80) != 0;
                long blockEndBit = bitsConsumed + ((long) (blockSize - 1) * 8L) + lastBits;
                if (tablePresent || ldTable == null) {
                    readTables();
                }

                while (bitsConsumed < blockEndBit && written < unpSize) {
                    int sym = decode(ldTable);
                    if (sym < 256) {
                        window[(int) (written & winMask)] = (byte) sym;
                        written++;
                        maybeFlush(out, crc);
                        continue;
                    }
                    if (sym == 256) {
                        int startOff = readFilterData();
                        int blockLen = readFilterData();
                        if (blockLen < 0 || blockLen > 0x400000) {
                            throw new IOException("RAR5 ungueltige Filter-Blockgroesse: " + blockLen);
                        }
                        FilterInst fi = new FilterInst();
                        fi.blockStart = written + (startOff & 0xFFFFFFFFL);
                        fi.blockLength = blockLen;
                        fi.type = readBits(3);
                        if (fi.type == FILTER_DELTA) {
                            fi.channels = readBits(5) + 1;
                        }
                        pendingFilters.addLast(fi);
                        continue;
                    }

                    int length;
                    long distance;
                    if (sym == 257) {
                        if (lastLength == 0) continue;
                        length = lastLength;
                        distance = oldDist[0];
                    } else if (sym < 262) {
                        int idx = sym - 258;
                        distance = oldDist[idx];
                        for (int j = idx; j > 0; j--) oldDist[j] = oldDist[j - 1];
                        oldDist[0] = distance;
                        length = slotToLength(decode(rdTable));
                        lastLength = length;
                    } else {
                        length = slotToLength(sym - 262);
                        int distSlot = decode(ddTable);
                        if (distSlot < 4) {
                            distance = distSlot + 1L;
                        } else {
                            int dBits = (distSlot >>> 1) - 1;
                            distance = (2L | (distSlot & 1)) << dBits;
                            if (dBits >= 4) {
                                if (dBits > 4) {
                                    distance += ((long) readBits(dBits - 4)) << 4;
                                }
                                distance += decode(lddTable);
                            } else {
                                distance += readBits(dBits);
                            }
                            distance += 1L;
                        }
                        if (distance > 0x100L) {
                            length++;
                            if (distance > 0x2000L) {
                                length++;
                                if (distance > 0x40000L) length++;
                            }
                        }
                        oldDist[3] = oldDist[2];
                        oldDist[2] = oldDist[1];
                        oldDist[1] = oldDist[0];
                        oldDist[0] = distance;
                        lastLength = length;
                    }

                    long left = Math.min(length, unpSize - written);
                    long srcPos = written - distance;
                    while (left > 0) {
                        window[(int) (written & winMask)] = srcPos >= 0
                                ? window[(int) (srcPos & winMask)] : 0;
                        written++;
                        srcPos++;
                        left--;
                    }
                    maybeFlush(out, crc);
                }
                skipToBit(blockEndBit);
                if (lastBlock) break;
            }
            flushAvailable(out, crc, true);
        }
    }

    private static String decodeRarName(byte[] buf, int off, int len, boolean unicodeFlag) {
        if (!unicodeFlag) {
            return new String(buf, off, len, StandardCharsets.UTF_8);
        }
        int nul = 0;
        while (nul < len && buf[off + nul] != 0) nul++;
        return new String(buf, off, nul, StandardCharsets.UTF_8);
    }

    /* ==================== 7z Binary Header Parsing ==================== */

    private static final class BufCursor {
        final byte[] b;
        int pos;

        BufCursor(byte[] b) {
            this.b = b;
        }

        int readU8() throws IOException {
            if (pos >= b.length) throw new EOFException("7z header truncated");
            return b[pos++] & 0xFF;
        }

        long readNum() throws IOException {
            int first = readU8();
            int mask = 0x80;
            long val = 0;
            for (int i = 0; i < 8; i++) {
                if ((first & mask) == 0) {
                    return val | ((long) (first & (mask - 1)) << (8 * i));
                }
                val |= ((long) readU8()) << (8 * i);
                mask >>>= 1;
            }
            return val;
        }

        byte[] readBytes(int len) throws IOException {
            if (len < 0 || pos + len > b.length) throw new EOFException("7z bytes truncated");
            byte[] out = Arrays.copyOfRange(b, pos, pos + len);
            pos += len;
            return out;
        }

        boolean[] readBools(int count) throws IOException {
            boolean[] out = new boolean[count];
            int allDef = readU8();
            if (allDef != 0) {
                Arrays.fill(out, true);
                return out;
            }
            int mask = 0;
            int cur = 0;
            for (int i = 0; i < count; i++) {
                if (mask == 0) { cur = readU8(); mask = 0x80; }
                out[i] = (cur & mask) != 0;
                mask >>>= 1;
            }
            return out;
        }
    }

    private static ArchiveIndex parseHeaderBytes(ByteSource src, byte[] hdr, int depth) throws IOException {
        if (depth > 4) throw new IOException("Zu tiefe 7z-Header-Verschachtelung");
        if (hdr.length == 0) return new ArchiveIndex();
        BufCursor c = new BufCursor(hdr);
        int id = c.readU8();
        if (id == 0x17) {
            /* EncodedHeader */
            StreamsInfo si = parseStreamsInfo(c);
            if (si.folders.size() != 1) throw new IOException("Ung\u00FCltiger 7z EncodedHeader");
            Folder f = si.folders.get(0);
            long sz = f.totalUnpackSize();
            if (sz <= 0 || sz > 64L * 1024 * 1024) throw new IOException("7z Header zu gross: " + sz);
            byte[] unpacked = new byte[(int) sz];
            try (InputStream in = openFolderStream(src, si, f)) {
                readFullyStream(in, unpacked);
            }
            return parseHeaderBytes(src, unpacked, depth + 1);
        }
        if (id != 0x01) throw new IOException("Unerwartete 7z Header-ID: 0x" + Integer.toHexString(id));

        ArchiveIndex idx = new ArchiveIndex();
        while (true) {
            int nid = c.readU8();
            if (nid == 0x00) break;
            if (nid == 0x02) {
                /* ArchiveProperties */
                while (c.readU8() != 0x00) {
                    long psz = c.readNum();
                    c.pos += (int) psz;
                }
            } else if (nid == 0x04) {
                idx.streams = parseStreamsInfo(c);
            } else if (nid == 0x05) {
                parseFilesInfo(c, idx);
            } else {
                throw new IOException("Unbekannte 7z Section ID: 0x" + Integer.toHexString(nid));
            }
        }
        return idx;
    }

    private static StreamsInfo parseStreamsInfo(BufCursor c) throws IOException {
        StreamsInfo si = new StreamsInfo();
        while (true) {
            int nid = c.readU8();
            if (nid == 0x00) break;
            if (nid == 0x06) {
                /* PackInfo */
                si.packPos = c.readNum();
                int numPack = (int) c.readNum();
                si.packSizes = new long[numPack];
                si.packOffsets = new long[numPack];
                while (true) {
                    int sub = c.readU8();
                    if (sub == 0x00) break;
                    if (sub == 0x09) {
                        long curOff = 32L + si.packPos;
                        for (int i = 0; i < numPack; i++) {
                            si.packSizes[i] = c.readNum();
                            si.packOffsets[i] = curOff;
                            curOff += si.packSizes[i];
                        }
                    } else if (sub == 0x0A) {
                        boolean[] def = c.readBools(numPack);
                        for (boolean b : def) {
                            if (b) c.pos += 4;
                        }
                    } else {
                        skipPropData(c);
                    }
                }
            } else if (nid == 0x07) {
                /* UnpackInfo */
                while (true) {
                    int sub = c.readU8();
                    if (sub == 0x00) break;
                    if (sub == 0x0B) {
                        int numFolders = (int) c.readNum();
                        int external = c.readU8();
                        if (external != 0) throw new IOException("Externe 7z-Header nicht unterst\u00FCtzt");
                        int packCursor = 0;
                        for (int fi = 0; fi < numFolders; fi++) {
                            Folder f = parseFolder(c);
                            f.firstPackStreamIndex = packCursor;
                            packCursor += f.packedIndices.size();
                            si.folders.add(f);
                        }
                    } else if (sub == 0x0C) {
                        for (Folder f : si.folders) {
                            f.unpackSizes = new long[f.totalOutStreams];
                            for (int i = 0; i < f.totalOutStreams; i++) {
                                f.unpackSizes[i] = c.readNum();
                            }
                        }
                    } else if (sub == 0x0A) {
                        boolean[] hasCrc = c.readBools(si.folders.size());
                        for (int i = 0; i < si.folders.size(); i++) {
                            if (hasCrc[i]) {
                                si.folders.get(i).hasUnpackCrc = true;
                                si.folders.get(i).unpackCrc = u32leInt(c.readBytes(4), 0) & 0xFFFFFFFFL;
                            }
                        }
                    } else {
                        skipPropData(c);
                    }
                }
            } else if (nid == 0x08) {
                /* SubStreamsInfo */
                int nf = si.folders.size();
                si.numSubStreams = new int[nf];
                Arrays.fill(si.numSubStreams, 1);
                List<Long> sizes = new ArrayList<>();
                List<Boolean> crcPresent = new ArrayList<>();
                List<Long> crcVals = new ArrayList<>();
                while (true) {
                    int sub = c.readU8();
                    if (sub == 0x00) break;
                    if (sub == 0x0D) {
                        for (int i = 0; i < nf; i++) si.numSubStreams[i] = (int) c.readNum();
                    } else if (sub == 0x09) {
                        for (int i = 0; i < nf; i++) {
                            int cnt = si.numSubStreams[i];
                            long sum = 0;
                            for (int k = 0; k < cnt - 1; k++) {
                                long v = c.readNum();
                                sizes.add(v);
                                sum += v;
                            }
                            sizes.add(si.folders.get(i).totalUnpackSize() - sum);
                        }
                    } else if (sub == 0x0A) {
                        int unknowns = 0;
                        for (int i = 0; i < nf; i++) {
                            if (si.numSubStreams[i] != 1 || !si.folders.get(i).hasUnpackCrc) {
                                unknowns += si.numSubStreams[i];
                            }
                        }
                        boolean[] def = c.readBools(unknowns);
                        long[] crcReads = new long[unknowns];
                        for (int u = 0; u < unknowns; u++) {
                            if (def[u]) crcReads[u] = u32leInt(c.readBytes(4), 0) & 0xFFFFFFFFL;
                        }
                        int ui = 0;
                        for (int i = 0; i < nf; i++) {
                            if (si.numSubStreams[i] == 1 && si.folders.get(i).hasUnpackCrc) {
                                crcPresent.add(true);
                                crcVals.add(si.folders.get(i).unpackCrc);
                            } else {
                                for (int k = 0; k < si.numSubStreams[i]; k++) {
                                    crcPresent.add(def[ui]);
                                    crcVals.add(crcReads[ui]);
                                    ui++;
                                }
                            }
                        }
                    } else {
                        skipPropData(c);
                    }
                }
                if (sizes.isEmpty()) {
                    for (int i = 0; i < nf; i++) {
                        if (si.numSubStreams[i] == 1) sizes.add(si.folders.get(i).totalUnpackSize());
                    }
                }
                si.subSizes = new long[sizes.size()];
                for (int i = 0; i < sizes.size(); i++) si.subSizes[i] = sizes.get(i);
                si.subHasCrc = new boolean[crcPresent.size()];
                si.subCrcs = new long[crcVals.size()];
                for (int i = 0; i < crcPresent.size(); i++) {
                    si.subHasCrc[i] = crcPresent.get(i);
                    si.subCrcs[i] = crcVals.get(i);
                }
            } else {
                skipPropData(c);
            }
        }
        if (si.subSizes.length == 0 && !si.folders.isEmpty()) {
            int nf = si.folders.size();
            si.numSubStreams = new int[nf];
            si.subSizes = new long[nf];
            si.subHasCrc = new boolean[nf];
            si.subCrcs = new long[nf];
            for (int i = 0; i < nf; i++) {
                si.numSubStreams[i] = 1;
                si.subSizes[i] = si.folders.get(i).totalUnpackSize();
                si.subHasCrc[i] = si.folders.get(i).hasUnpackCrc;
                si.subCrcs[i] = si.folders.get(i).unpackCrc;
            }
        }
        return si;
    }

    private static Folder parseFolder(BufCursor c) throws IOException {
        Folder f = new Folder();
        int numCoders = (int) c.readNum();
        int inOff = 0;
        int outOff = 0;
        for (int i = 0; i < numCoders; i++) {
            CoderInfo ci = new CoderInfo();
            int flags = c.readU8();
            int idSz = flags & 0x0F;
            ci.id = c.readBytes(idSz);
            if ((flags & 0x10) != 0) {
                ci.numInStreams = (int) c.readNum();
                ci.numOutStreams = (int) c.readNum();
            }
            if ((flags & 0x20) != 0) {
                int pSz = (int) c.readNum();
                ci.props = c.readBytes(pSz);
            }
            ci.firstInIndex = inOff;
            ci.firstOutIndex = outOff;
            inOff += ci.numInStreams;
            outOff += ci.numOutStreams;
            f.coders.add(ci);
        }
        f.totalInStreams = inOff;
        f.totalOutStreams = outOff;

        int numBindPairs = f.totalOutStreams - 1;
        boolean[] boundOut = new boolean[f.totalOutStreams];
        boolean[] boundIn = new boolean[f.totalInStreams];
        for (int i = 0; i < numBindPairs; i++) {
            BindPair bp = new BindPair();
            bp.inIndex = (int) c.readNum();
            bp.outIndex = (int) c.readNum();
            f.bindPairs.add(bp);
            if (bp.inIndex < boundIn.length) boundIn[bp.inIndex] = true;
            if (bp.outIndex < boundOut.length) boundOut[bp.outIndex] = true;
        }
        for (int i = 0; i < boundOut.length; i++) {
            if (!boundOut[i]) { f.finalOutIndex = i; break; }
        }
        int numPacked = f.totalInStreams - numBindPairs;
        if (numPacked == 1) {
            for (int i = 0; i < boundIn.length; i++) {
                if (!boundIn[i]) { f.packedIndices.add(i); break; }
            }
        } else {
            for (int i = 0; i < numPacked; i++) {
                f.packedIndices.add((int) c.readNum());
            }
        }
        return f;
    }

    private static void parseFilesInfo(BufCursor c, ArchiveIndex idx) throws IOException {
        int numFiles = (int) c.readNum();
        boolean[] emptyStream = new boolean[numFiles];
        boolean[] emptyFile = new boolean[numFiles];
        boolean[] isAnti = new boolean[numFiles];
        String[] names = new String[numFiles];

        while (true) {
            int propId = c.readU8();
            if (propId == 0x00) break;
            long size = c.readNum();
            int end = c.pos + (int) size;
            if (propId == 0x0E) {
                emptyStream = readRawBitmap(c, numFiles);
            } else if (propId == 0x0F) {
                int cnt = countTrue(emptyStream);
                emptyFile = readRawBitmap(c, cnt);
            } else if (propId == 0x10) {
                int cnt = countTrue(emptyStream);
                isAnti = readRawBitmap(c, cnt);
            } else if (propId == 0x11) {
                int ext = c.readU8();
                if (ext != 0) throw new IOException("Externe 7z-Dateinamen nicht unterst\u00FCtzt");
                byte[] utf16 = c.readBytes(end - c.pos);
                String decoded = new String(utf16, StandardCharsets.UTF_16LE);
                int cur = 0;
                for (int i = 0; i < numFiles; i++) {
                    int nul = decoded.indexOf('\0', cur);
                    if (nul < 0) nul = decoded.length();
                    names[i] = decoded.substring(cur, nul).replace('\\', '/');
                    cur = nul + 1;
                }
            }
            c.pos = end;
        }

        StreamsInfo si = idx.streams;
        int subIdx = 0;
        int emptyIdx = 0;
        int curFolder = 0;
        long offsetInFolder = 0;
        int leftInFolder = si.folders.isEmpty() ? 0 : si.numSubStreams[0];

        for (int i = 0; i < numFiles; i++) {
            String path = names[i] == null ? "" : names[i];
            EntryInfo e = new EntryInfo();
            e.path = path;
            if (emptyStream[i]) {
                boolean fileZero = emptyIdx < emptyFile.length && emptyFile[emptyIdx];
                boolean anti = emptyIdx < isAnti.length && isAnti[emptyIdx];
                emptyIdx++;
                if (anti) continue;
                e.isDir = !fileZero;
                e.folderIndex = -1;
                e.size = 0;
            } else {
                while (curFolder < si.numSubStreams.length && leftInFolder == 0) {
                    curFolder++;
                    offsetInFolder = 0;
                    if (curFolder < si.numSubStreams.length) leftInFolder = si.numSubStreams[curFolder];
                }
                e.isDir = false;
                e.folderIndex = curFolder;
                e.offsetInFolder = offsetInFolder;
                e.size = subIdx < si.subSizes.length ? si.subSizes[subIdx] : 0;
                if (subIdx < si.subHasCrc.length && si.subHasCrc[subIdx]) {
                    e.hasCrc = true;
                    e.crc32 = si.subCrcs[subIdx];
                }
                offsetInFolder += e.size;
                subIdx++;
                leftInFolder--;
            }
            if (!e.path.isEmpty()) idx.entries.add(e);
        }
    }

    private static boolean[] readRawBitmap(BufCursor c, int count) throws IOException {
        boolean[] out = new boolean[count];
        int mask = 0;
        int cur = 0;
        for (int i = 0; i < count; i++) {
            if (mask == 0) { cur = c.readU8(); mask = 0x80; }
            out[i] = (cur & mask) != 0;
            mask >>>= 1;
        }
        return out;
    }

    private static int countTrue(boolean[] arr) {
        int n = 0;
        for (boolean b : arr) if (b) n++;
        return n;
    }

    private static void skipPropData(BufCursor c) throws IOException {
        long sz = c.readNum();
        c.pos += (int) sz;
    }

    /* ==================== Coder Pipeline Construction ==================== */

    private static InputStream openFolderStream(ByteSource src, StreamsInfo si, Folder folder)
            throws IOException {
        return buildOutStream(src, si, folder, folder.finalOutIndex);
    }

    private static InputStream buildOutStream(ByteSource src, StreamsInfo si, Folder folder, int outIndex)
            throws IOException {
        CoderInfo target = null;
        for (CoderInfo c : folder.coders) {
            if (outIndex >= c.firstOutIndex && outIndex < c.firstOutIndex + c.numOutStreams) {
                target = c;
                break;
            }
        }
        if (target == null) throw new IOException("7z Coder f\u00FCr outIndex fehlt: " + outIndex);

        InputStream[] ins = new InputStream[target.numInStreams];
        for (int localIn = 0; localIn < target.numInStreams; localIn++) {
            int gIn = target.firstInIndex + localIn;
            int boundFromOut = -1;
            for (BindPair bp : folder.bindPairs) {
                if (bp.inIndex == gIn) { boundFromOut = bp.outIndex; break; }
            }
            if (boundFromOut >= 0) {
                ins[localIn] = buildOutStream(src, si, folder, boundFromOut);
            } else {
                int pSlot = folder.packedIndices.indexOf(gIn);
                if (pSlot < 0) throw new IOException("Ungebundener 7z Input fehlt: " + gIn);
                int packIdx = folder.firstPackStreamIndex + pSlot;
                ins[localIn] = src.openSlice(si.packOffsets[packIdx], si.packSizes[packIdx]);
            }
        }

        long outSize = (outIndex >= 0 && outIndex < folder.unpackSizes.length)
                ? folder.unpackSizes[outIndex] : -1L;
        return wrapCoderDecoder(target, ins, outSize);
    }

    private static InputStream wrapCoderDecoder(CoderInfo ci, InputStream[] ins, long outSize)
            throws IOException {
        byte[] id = ci.id;
        if (id.length == 1 && id[0] == 0x00) {
            return new BoundedStream(ins[0], outSize);
        }
        if (id.length == 3 && id[0] == 0x03 && id[1] == 0x01 && id[2] == 0x01) {
            return new Lzma1InputStream(ins[0], ci.props, outSize);
        }
        if (id.length == 1 && id[0] == 0x21) {
            return new Lzma2InputStream(ins[0], ci.props, outSize);
        }
        if (id.length == 1 && id[0] == 0x03) {
            int dist = (ci.props.length > 0 ? (ci.props[0] & 0xFF) : 0) + 1;
            return new DeltaInputStream(ins[0], dist);
        }
        if (id.length == 4 && id[0] == 0x03 && id[1] == 0x03 && id[2] == 0x01 && id[3] == 0x03) {
            return new BcjX86InputStream(ins[0]);
        }
        if (id.length == 4 && id[0] == 0x03 && id[1] == 0x03 && id[2] == 0x01 && id[3] == 0x1B) {
            return new Bcj2InputStream(ins[0], ins[1], ins[2], ins[3], outSize);
        }
        throw new IOException("Nicht unterst\u00FCtzter 7z-Coder: " + toHex(id));
    }

    /* ==================== LZMA Dictionary + RangeDecoder + LZMA1 / LZMA2 ==================== */

    private static final class RingDict {
        private static final int CHUNK_SHIFT = 24; /* 16 MiB lazy chunks (supports up to 256 MiB dicts cleanly) */
        private static final int CHUNK_SIZE = 1 << CHUNK_SHIFT;
        private static final int CHUNK_MASK = CHUNK_SIZE - 1;
        final byte[][] chunks;
        final int cap;
        int pos;
        long totalWritten;

        RingDict(int dictBytes) {
            this.cap = Math.max(4096, dictBytes);
            int nChunks = (int) (((long) this.cap + CHUNK_SIZE - 1L) >>> CHUNK_SHIFT);
            this.chunks = new byte[Math.max(1, nChunks)][];
        }

        void reset() {
            Arrays.fill(chunks, null);
            pos = 0;
            totalWritten = 0L;
        }

        void put(byte b) {
            int cIdx = pos >>> CHUNK_SHIFT;
            byte[] ch = chunks[cIdx];
            if (ch == null) {
                int cLen = Math.min(CHUNK_SIZE, cap - (cIdx << CHUNK_SHIFT));
                ch = new byte[cLen];
                chunks[cIdx] = ch;
            }
            ch[pos & CHUNK_MASK] = b;
            if (++pos >= cap) pos = 0;
            totalWritten++;
        }

        byte get(int dist0) throws IOException {
            if (dist0 < 0 || (long) dist0 >= totalWritten || dist0 >= cap) {
                throw new IOException("Ung\u00FCltige LZMA Back-Reference (dist=" + dist0
                        + ", written=" + totalWritten + ", cap=" + cap + ")");
            }
            int idx = pos - dist0 - 1;
            if (idx < 0) idx += cap;
            byte[] ch = chunks[idx >>> CHUNK_SHIFT];
            return ch == null ? 0 : ch[idx & CHUNK_MASK];
        }
    }

    private static final class LzmaRangeDec {
        private final InputStream in;
        long range = 0xFFFFFFFFL;
        long code;
        boolean eof;

        LzmaRangeDec(InputStream in) {
            this.in = in;
        }

        void init() throws IOException {
            range = 0xFFFFFFFFL;
            code = 0;
            eof = false;
            for (int i = 0; i < 5; i++) {
                code = ((code << 8) | readU8()) & 0xFFFFFFFFL;
            }
        }

        private int readU8() throws IOException {
            int b = in.read();
            if (b < 0) {
                eof = true;
                return 0;
            }
            return b;
        }

        void normalize() throws IOException {
            if (range < 0x01000000L) {
                range = (range << 8) & 0xFFFFFFFFL;
                code = ((code << 8) | readU8()) & 0xFFFFFFFFL;
            }
        }

        int decodeBit(short[] probs, int idx) throws IOException {
            int p = probs[idx];
            long bound = (range >>> 11) * p;
            if (code < bound) {
                range = bound;
                probs[idx] = (short) (p + ((2048 - p) >>> 5));
                normalize();
                return 0;
            }
            range -= bound;
            code -= bound;
            probs[idx] = (short) (p - (p >>> 5));
            normalize();
            return 1;
        }

        int decodeBitTree(short[] probs, int offset, int numBits) throws IOException {
            int m = 1;
            for (int i = 0; i < numBits; i++) {
                m = (m << 1) | decodeBit(probs, offset + m);
            }
            return m - (1 << numBits);
        }

        int decodeReverseBitTree(short[] probs, int offset, int numBits) throws IOException {
            int m = 1;
            int sym = 0;
            for (int i = 0; i < numBits; i++) {
                int bit = decodeBit(probs, offset + m);
                m = (m << 1) | bit;
                sym |= (bit << i);
            }
            return sym;
        }

        int decodeDirectBits(int numBits) throws IOException {
            int res = 0;
            for (int i = 0; i < numBits; i++) {
                range >>>= 1;
                res <<= 1;
                if (code >= range) {
                    code -= range;
                    res |= 1;
                }
                normalize();
            }
            return res;
        }
    }

    private static final class LzmaLenDec {
        final short[] choice = new short[2];
        final short[] low = new short[16 * 8];
        final short[] mid = new short[16 * 8];
        final short[] high = new short[256];

        void reset() {
            Arrays.fill(choice, (short) 1024);
            Arrays.fill(low, (short) 1024);
            Arrays.fill(mid, (short) 1024);
            Arrays.fill(high, (short) 1024);
        }

        int decode(LzmaRangeDec rc, int posState) throws IOException {
            if (rc.decodeBit(choice, 0) == 0) {
                return rc.decodeBitTree(low, posState << 3, 3);
            }
            if (rc.decodeBit(choice, 1) == 0) {
                return 8 + rc.decodeBitTree(mid, posState << 3, 3);
            }
            return 16 + rc.decodeBitTree(high, 0, 8);
        }
    }

    private static final class LzmaCore {
        int lc, lp, pb;
        int lpMask, pbMask;
        short[] litProbs = new short[0];

        final short[] isMatch = new short[12 * 16];
        final short[] isRep = new short[12];
        final short[] isRepG0 = new short[12];
        final short[] isRepG1 = new short[12];
        final short[] isRepG2 = new short[12];
        final short[] isRep0Long = new short[12 * 16];
        final short[] posSlot = new short[4 * 64];
        final short[] posSpecial = new short[115];
        final short[] posAlign = new short[16];
        final LzmaLenDec lenDec = new LzmaLenDec();
        final LzmaLenDec repLenDec = new LzmaLenDec();

        int state;
        int rep0, rep1, rep2, rep3;
        final RingDict dict;

        LzmaCore(int dictBytes) {
            this.dict = new RingDict(dictBytes);
        }

        void setProps(int lc, int lp, int pb) {
            this.lc = lc;
            this.lp = lp;
            this.pb = pb;
            this.lpMask = (1 << lp) - 1;
            this.pbMask = (1 << pb) - 1;
            int need = 0x300 << (lc + lp);
            if (litProbs.length != need) litProbs = new short[need];
        }

        void resetStateAndProbs() {
            state = 0;
            rep0 = rep1 = rep2 = rep3 = 0;
            Arrays.fill(litProbs, (short) 1024);
            Arrays.fill(isMatch, (short) 1024);
            Arrays.fill(isRep, (short) 1024);
            Arrays.fill(isRepG0, (short) 1024);
            Arrays.fill(isRepG1, (short) 1024);
            Arrays.fill(isRepG2, (short) 1024);
            Arrays.fill(isRep0Long, (short) 1024);
            Arrays.fill(posSlot, (short) 1024);
            Arrays.fill(posSpecial, (short) 1024);
            Arrays.fill(posAlign, (short) 1024);
            lenDec.reset();
            repLenDec.reset();
        }

        int decodeChunk(LzmaRangeDec rc, long targetOutBytes, byte[] dst, int dstOff, int dstMax)
                throws IOException {
            int written = 0;
            while (written < dstMax && (targetOutBytes < 0 || written < targetOutBytes)) {
                int posState = (int) (dict.totalWritten & pbMask);
                if (rc.decodeBit(isMatch, (state << 4) + posState) == 0) {
                    byte prev = dict.totalWritten == 0 ? 0 : dict.get(0);
                    int litBase = (((posState & lpMask) << lc)
                            + ((prev & 0xFF) >>> (8 - lc))) * 0x300;
                    /* Correct literal posMask: uses dict.totalWritten & lpMask! */
                    int trueLp = (int) (dict.totalWritten & lpMask);
                    litBase = ((trueLp << lc) + ((prev & 0xFF) >>> (8 - lc))) * 0x300;
                    int sym = 1;
                    if (state >= 7) {
                        int matchByte = dict.get(rep0) & 0xFF;
                        while (sym < 0x100) {
                            int matchBit = (matchByte >>> 7) & 1;
                            matchByte <<= 1;
                            int bit = rc.decodeBit(litProbs, litBase + (((1 + matchBit) << 8) + sym));
                            sym = (sym << 1) | bit;
                            if (matchBit != bit) break;
                        }
                    }
                    while (sym < 0x100) {
                        sym = (sym << 1) | rc.decodeBit(litProbs, litBase + sym);
                    }
                    byte b = (byte) sym;
                    dict.put(b);
                    dst[dstOff + written++] = b;
                    state = state < 4 ? 0 : (state < 10 ? state - 3 : state - 6);
                } else {
                    int len;
                    if (rc.decodeBit(isRep, state) == 1) {
                        len = 0;
                        if (rc.decodeBit(isRepG0, state) == 0) {
                            if (rc.decodeBit(isRep0Long, (state << 4) + posState) == 0) {
                                state = state < 7 ? 9 : 11;
                                len = 1;
                            }
                        } else {
                            int dist;
                            if (rc.decodeBit(isRepG1, state) == 0) {
                                dist = rep1;
                            } else {
                                if (rc.decodeBit(isRepG2, state) == 0) {
                                    dist = rep2;
                                } else {
                                    dist = rep3;
                                    rep3 = rep2;
                                }
                                rep2 = rep1;
                            }
                            rep1 = rep0;
                            rep0 = dist;
                        }
                        if (len == 0) {
                            len = 2 + repLenDec.decode(rc, posState);
                            state = state < 7 ? 8 : 11;
                        }
                    } else {
                        rep3 = rep2;
                        rep2 = rep1;
                        rep1 = rep0;
                        len = 2 + lenDec.decode(rc, posState);
                        state = state < 7 ? 7 : 10;
                        int lps = Math.min(len - 2, 3);
                        int ps = rc.decodeBitTree(posSlot, lps << 6, 6);
                        if (ps >= 4) {
                            int numDirect = (ps >>> 1) - 1;
                            rep0 = (2 | (ps & 1)) << numDirect;
                            if (ps < 14) {
                                rep0 += rc.decodeReverseBitTree(posSpecial, rep0 - ps, numDirect);
                            } else {
                                rep0 += rc.decodeDirectBits(numDirect - 4) << 4;
                                rep0 += rc.decodeReverseBitTree(posAlign, 0, 4);
                                if (rep0 == -1) return written; /* EOS marker */
                            }
                        } else {
                            rep0 = ps;
                        }
                    }
                    int copyLen = len;
                    while (copyLen > 0) {
                        byte b = dict.get(rep0);
                        dict.put(b);
                        dst[dstOff + written++] = b;
                        copyLen--;
                    }
                }
            }
            return written;
        }
    }

    /** Chunk-buffered LZMA1 stream (maintains exact pending copy length across read() calls). */
    private static final class Lzma1InputStream extends InputStream {
        private final LzmaRangeDec rc;
        private final LzmaCore core;
        private long outRem;
        private byte[] spill = new byte[65536];
        private int spillOff;
        private int spillLen;
        private boolean inited;
        private boolean finished;
        private int pendingCopyLen;

        Lzma1InputStream(InputStream in, byte[] props, long outSize) throws IOException {
            if (props.length < 5) throw new IOException("Ung\u00FCltige LZMA1 Props");
            int d = props[0] & 0xFF;
            int lc = d % 9;
            d /= 9;
            int lp = d % 5;
            int pb = d / 5;
            long rawDict = u32le(props, 1);
            int dictBytes = clampDictSize(rawDict, outSize);
            this.core = new LzmaCore(dictBytes);
            this.core.setProps(lc, lp, pb);
            this.core.resetStateAndProbs();
            this.rc = new LzmaRangeDec(in);
            this.outRem = outSize;
        }

        @Override public int read() throws IOException {
            byte[] b = new byte[1];
            int n = read(b, 0, 1);
            return n <= 0 ? -1 : (b[0] & 0xFF);
        }

        @Override public int read(byte[] dst, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (!inited) { rc.init(); inited = true; }
            if (spillOff < spillLen) {
                int take = Math.min(len, spillLen - spillOff);
                System.arraycopy(spill, spillOff, dst, off, take);
                spillOff += take;
                return take;
            }
            if (finished || outRem == 0) return -1;

            int cap = outRem > 0 ? (int) Math.min(spill.length - 300, outRem) : (spill.length - 300);
            if (cap <= 0) return -1;
            int produced = decodeUpTo(core, rc, cap);
            if (produced <= 0) { finished = true; return -1; }
            if (outRem > 0) outRem = Math.max(0L, outRem - produced);
            int give = Math.min(len, produced);
            System.arraycopy(spill, 0, dst, off, give);
            spillOff = give;
            spillLen = produced;
            return give;
        }

        private int decodeUpTo(LzmaCore c, LzmaRangeDec r, int softLimit) throws IOException {
            int written = 0;
            while (pendingCopyLen > 0 && written < softLimit) {
                byte b = c.dict.get(c.rep0);
                c.dict.put(b);
                spill[written++] = b;
                pendingCopyLen--;
            }
            while (written < softLimit) {
                int posState = (int) (c.dict.totalWritten & c.pbMask);
                if (r.decodeBit(c.isMatch, (c.state << 4) + posState) == 0) {
                    byte prev = c.dict.totalWritten == 0 ? 0 : c.dict.get(0);
                    int trueLp = (int) (c.dict.totalWritten & c.lpMask);
                    int litBase = ((trueLp << c.lc) + ((prev & 0xFF) >>> (8 - c.lc))) * 0x300;
                    int sym = 1;
                    if (c.state >= 7) {
                        int matchByte = c.dict.get(c.rep0) & 0xFF;
                        while (sym < 0x100) {
                            int matchBit = (matchByte >>> 7) & 1;
                            matchByte <<= 1;
                            int bit = r.decodeBit(c.litProbs, litBase + (((1 + matchBit) << 8) + sym));
                            sym = (sym << 1) | bit;
                            if (matchBit != bit) break;
                        }
                    }
                    while (sym < 0x100) {
                        sym = (sym << 1) | r.decodeBit(c.litProbs, litBase + sym);
                    }
                    byte b = (byte) sym;
                    c.dict.put(b);
                    spill[written++] = b;
                    c.state = c.state < 4 ? 0 : (c.state < 10 ? c.state - 3 : c.state - 6);
                } else {
                    int mLen;
                    if (r.decodeBit(c.isRep, c.state) == 1) {
                        mLen = 0;
                        if (r.decodeBit(c.isRepG0, c.state) == 0) {
                            if (r.decodeBit(c.isRep0Long, (c.state << 4) + posState) == 0) {
                                c.state = c.state < 7 ? 9 : 11;
                                mLen = 1;
                            }
                        } else {
                            int dist;
                            if (r.decodeBit(c.isRepG1, c.state) == 0) {
                                dist = c.rep1;
                            } else {
                                if (r.decodeBit(c.isRepG2, c.state) == 0) {
                                    dist = c.rep2;
                                } else {
                                    dist = c.rep3;
                                    c.rep3 = c.rep2;
                                }
                                c.rep2 = c.rep1;
                            }
                            c.rep1 = c.rep0;
                            c.rep0 = dist;
                        }
                        if (mLen == 0) {
                            mLen = 2 + c.repLenDec.decode(r, posState);
                            c.state = c.state < 7 ? 8 : 11;
                        }
                    } else {
                        c.rep3 = c.rep2;
                        c.rep2 = c.rep1;
                        c.rep1 = c.rep0;
                        mLen = 2 + c.lenDec.decode(r, posState);
                        c.state = c.state < 7 ? 7 : 10;
                        int lps = Math.min(mLen - 2, 3);
                        int ps = r.decodeBitTree(c.posSlot, lps << 6, 6);
                        if (ps >= 4) {
                            int numDirect = (ps >>> 1) - 1;
                            c.rep0 = (2 | (ps & 1)) << numDirect;
                            if (ps < 14) {
                                c.rep0 += r.decodeReverseBitTree(c.posSpecial, c.rep0 - ps, numDirect);
                            } else {
                                c.rep0 += r.decodeDirectBits(numDirect - 4) << 4;
                                c.rep0 += r.decodeReverseBitTree(c.posAlign, 0, 4);
                                if (c.rep0 == -1) {
                                    finished = true;
                                    break;
                                }
                            }
                        } else {
                            c.rep0 = ps;
                        }
                    }
                    int takeNow = Math.min(mLen, spill.length - written);
                    pendingCopyLen = mLen - takeNow;
                    while (takeNow > 0) {
                        byte b = c.dict.get(c.rep0);
                        c.dict.put(b);
                        spill[written++] = b;
                        takeNow--;
                    }
                    if (pendingCopyLen > 0) break;
                }
            }
            return written;
        }
    }

    /** Chunk-streaming LZMA2 decoder (resizes spill to max 2 MiB chunk size, O(dictSize) memory). */
    private static final class Lzma2InputStream extends InputStream {
        private final InputStream in;
        private final LzmaCore core;
        private long outRem;
        private byte[] chunkBuf = new byte[65536];
        private int chunkOff;
        private int chunkLen;
        private boolean finished;
        private boolean propsSet;

        Lzma2InputStream(InputStream in, byte[] props, long outSize) throws IOException {
            if (props.length < 1) throw new IOException("Ung\u00FCltige LZMA2 Props");
            int pv = props[0] & 0xFF;
            long rawDict = (pv >= 40) ? 0xFFFFFFFFL : ((2L | (pv & 1)) << ((pv >>> 1) + 11));
            int dictBytes = clampDictSize(rawDict, outSize);
            this.core = new LzmaCore(dictBytes);
            this.in = in;
            this.outRem = outSize;
        }

        @Override public int read() throws IOException {
            byte[] b = new byte[1];
            int n = read(b, 0, 1);
            return n <= 0 ? -1 : (b[0] & 0xFF);
        }

        @Override public int read(byte[] dst, int off, int len) throws IOException {
            if (len == 0) return 0;
            while (chunkOff >= chunkLen) {
                if (finished || outRem == 0) return -1;
                if (!decodeNextLzma2Block()) {
                    finished = true;
                    return -1;
                }
            }
            int take = Math.min(len, chunkLen - chunkOff);
            System.arraycopy(chunkBuf, chunkOff, dst, off, take);
            chunkOff += take;
            return take;
        }

        private boolean decodeNextLzma2Block() throws IOException {
            int ctrl = in.read();
            if (ctrl < 0 || ctrl == 0x00) return false;
            if (ctrl == 0x01 || ctrl == 0x02) {
                if (ctrl == 0x01) core.dict.reset();
                int unpSz = readU16BE(in) + 1;
                ensureChunkCap(unpSz);
                readFullyStream(in, chunkBuf, 0, unpSz);
                for (int i = 0; i < unpSz; i++) core.dict.put(chunkBuf[i]);
                chunkOff = 0;
                chunkLen = unpSz;
                if (outRem > 0) outRem = Math.max(0L, outRem - unpSz);
                return true;
            }
            if ((ctrl & 0x80) == 0) {
                throw new IOException("Ung\u00FCltiger LZMA2 Control-Byte: 0x" + Integer.toHexString(ctrl));
            }
            int mode = (ctrl >>> 5) & 0x03;
            int unpSz = (((ctrl & 0x1F) << 16) | readU16BE(in)) + 1;
            int packSz = readU16BE(in) + 1;
            if (mode == 3) core.dict.reset();
            if (mode >= 2) {
                int p = in.read();
                if (p < 0 || p > 224) throw new IOException("Ung\u00FCltige LZMA2 Prop: " + p);
                int lc = p % 9;
                p /= 9;
                int lp = p % 5;
                int pb = p / 5;
                core.setProps(lc, lp, pb);
                propsSet = true;
            } else if (!propsSet) {
                throw new IOException("LZMA2 Chunk ohne vorherige Properties");
            }
            if (mode >= 1) core.resetStateAndProbs();

            byte[] comp = new byte[packSz];
            readFullyStream(in, comp);
            ensureChunkCap(unpSz + 280);
            LzmaRangeDec rc = new LzmaRangeDec(new ByteArrayInputStream(comp));
            rc.init();
            int got = decodeLzma2BlockExact(core, rc, unpSz);
            if (got != unpSz) {
                throw new IOException("LZMA2 Blocklaenge mismatch: got=" + got + " want=" + unpSz);
            }
            chunkOff = 0;
            chunkLen = got;
            if (outRem > 0) outRem = Math.max(0L, outRem - got);
            return true;
        }

        private int decodeLzma2BlockExact(LzmaCore c, LzmaRangeDec r, int unpSz) throws IOException {
            int written = 0;
            while (written < unpSz) {
                int posState = (int) (c.dict.totalWritten & c.pbMask);
                if (r.decodeBit(c.isMatch, (c.state << 4) + posState) == 0) {
                    byte prev = c.dict.totalWritten == 0 ? 0 : c.dict.get(0);
                    int trueLp = (int) (c.dict.totalWritten & c.lpMask);
                    int litBase = ((trueLp << c.lc) + ((prev & 0xFF) >>> (8 - c.lc))) * 0x300;
                    int sym = 1;
                    if (c.state >= 7) {
                        int matchByte = c.dict.get(c.rep0) & 0xFF;
                        while (sym < 0x100) {
                            int matchBit = (matchByte >>> 7) & 1;
                            matchByte <<= 1;
                            int bit = r.decodeBit(c.litProbs, litBase + (((1 + matchBit) << 8) + sym));
                            sym = (sym << 1) | bit;
                            if (matchBit != bit) break;
                        }
                    }
                    while (sym < 0x100) {
                        sym = (sym << 1) | r.decodeBit(c.litProbs, litBase + sym);
                    }
                    byte b = (byte) sym;
                    c.dict.put(b);
                    chunkBuf[written++] = b;
                    c.state = c.state < 4 ? 0 : (c.state < 10 ? c.state - 3 : c.state - 6);
                } else {
                    int mLen;
                    if (r.decodeBit(c.isRep, c.state) == 1) {
                        mLen = 0;
                        if (r.decodeBit(c.isRepG0, c.state) == 0) {
                            if (r.decodeBit(c.isRep0Long, (c.state << 4) + posState) == 0) {
                                c.state = c.state < 7 ? 9 : 11;
                                mLen = 1;
                            }
                        } else {
                            int dist;
                            if (r.decodeBit(c.isRepG1, c.state) == 0) {
                                dist = c.rep1;
                            } else {
                                if (r.decodeBit(c.isRepG2, c.state) == 0) {
                                    dist = c.rep2;
                                } else {
                                    dist = c.rep3;
                                    c.rep3 = c.rep2;
                                }
                                c.rep2 = c.rep1;
                            }
                            c.rep1 = c.rep0;
                            c.rep0 = dist;
                        }
                        if (mLen == 0) {
                            mLen = 2 + c.repLenDec.decode(r, posState);
                            c.state = c.state < 7 ? 8 : 11;
                        }
                    } else {
                        c.rep3 = c.rep2;
                        c.rep2 = c.rep1;
                        c.rep1 = c.rep0;
                        mLen = 2 + c.lenDec.decode(r, posState);
                        c.state = c.state < 7 ? 7 : 10;
                        int lps = Math.min(mLen - 2, 3);
                        int ps = r.decodeBitTree(c.posSlot, lps << 6, 6);
                        if (ps >= 4) {
                            int numDirect = (ps >>> 1) - 1;
                            c.rep0 = (2 | (ps & 1)) << numDirect;
                            if (ps < 14) {
                                c.rep0 += r.decodeReverseBitTree(c.posSpecial, c.rep0 - ps, numDirect);
                            } else {
                                c.rep0 += r.decodeDirectBits(numDirect - 4) << 4;
                                c.rep0 += r.decodeReverseBitTree(c.posAlign, 0, 4);
                            }
                        } else {
                            c.rep0 = ps;
                        }
                    }
                    while (mLen > 0 && written < unpSz) {
                        byte b = c.dict.get(c.rep0);
                        c.dict.put(b);
                        chunkBuf[written++] = b;
                        mLen--;
                    }
                }
            }
            return written;
        }

        private void ensureChunkCap(int need) {
            if (chunkBuf.length < need) chunkBuf = new byte[need];
        }
    }

    /* ==================== Delta, x86 BCJ & BCJ2 Streaming Filters ==================== */

    private static final class DeltaInputStream extends InputStream {
        private final InputStream in;
        private final int dist;
        private final byte[] state = new byte[256];
        private int pos;

        DeltaInputStream(InputStream in, int dist) {
            this.in = in;
            this.dist = Math.max(1, Math.min(256, dist));
        }

        @Override public int read() throws IOException {
            int b = in.read();
            if (b < 0) return -1;
            int out = (b + state[(pos + dist) & 0xFF]) & 0xFF;
            state[pos] = (byte) out;
            pos = (pos - 1) & 0xFF;
            return out;
        }

        @Override public int read(byte[] dst, int off, int len) throws IOException {
            int n = in.read(dst, off, len);
            if (n <= 0) return n;
            for (int i = 0; i < n; i++) {
                int out = ((dst[off + i] & 0xFF) + state[(pos + dist) & 0xFF]) & 0xFF;
                state[pos] = (byte) out;
                pos = (pos - 1) & 0xFF;
                dst[off + i] = (byte) out;
            }
            return n;
        }
    }

    /** Streaming LZMA SDK x86 BCJ filter matching coder {@code 03030103}. */
    private static final class BcjX86InputStream extends InputStream {
        private final InputStream in;
        private final byte[] buf = new byte[65536];
        private int pos;
        private int readyEnd;
        private int end;
        private int state;
        private int nowPos = 5;
        private boolean eof;

        BcjX86InputStream(InputStream in) {
            this.in = in;
        }

        @Override public int read() throws IOException {
            byte[] b = new byte[1];
            int n = read(b, 0, 1);
            return n <= 0 ? -1 : (b[0] & 0xFF);
        }

        @Override public int read(byte[] dst, int off, int len) throws IOException {
            if (len == 0) return 0;
            while (pos >= readyEnd) {
                if (eof) return -1;
                int rem = end - readyEnd;
                if (rem > 0 && readyEnd > 0) System.arraycopy(buf, readyEnd, buf, 0, rem);
                pos = 0;
                readyEnd = 0;
                end = rem;
                while (!eof && end < 64 && end < buf.length) {
                    int got = in.read(buf, end, buf.length - end);
                    if (got < 0) eof = true;
                    else end += got;
                }
                if (end == 0 && eof) return -1;
                if (eof) {
                    if (end >= 5) x86Convert(buf, end, nowPos);
                    readyEnd = end;
                    nowPos += readyEnd;
                } else {
                    int conv = x86Convert(buf, end, nowPos);
                    readyEnd = conv;
                    nowPos += readyEnd;
                }
            }
            int give = Math.min(len, readyEnd - pos);
            System.arraycopy(buf, pos, dst, off, give);
            pos += give;
            return give;
        }

        private static final boolean[] MASK_ALLOWED = {true, true, true, false, true, false, false, false};
        private static final int[] MASK_BITNUM = {0, 1, 2, 2, 3, 3, 3, 3};

        private int x86Convert(byte[] data, int size, int ip) {
            int i = 0;
            int limit = size - 5;
            int prevPos = 0;
            int mask = state;
            while (i <= limit) {
                int b = data[i] & 0xFF;
                if (b != 0xE8 && b != 0xE9) {
                    i++;
                    continue;
                }
                int offset = i - prevPos;
                prevPos = i;
                if (offset > 5) {
                    mask = 0;
                } else {
                    for (int k = 0; k < offset; k++) {
                        mask &= 0x77;
                        mask <<= 1;
                    }
                }
                int b4 = data[i + 4] & 0xFF;
                int m = (mask >> 1) & 7;
                if ((b4 == 0x00 || b4 == 0xFF) && MASK_ALLOWED[m]) {
                    int src = (data[i + 1] & 0xFF)
                            | ((data[i + 2] & 0xFF) << 8)
                            | ((data[i + 3] & 0xFF) << 16)
                            | (b4 << 24);
                    int dest;
                    while (true) {
                        dest = src - (ip + i);
                        if (m == 0) break;
                        int idx = MASK_BITNUM[m] << 3;
                        int msb = (dest >>> (24 - idx)) & 0xFF;
                        if (msb != 0x00 && msb != 0xFF) break;
                        src = dest ^ ((1 << (32 - idx)) - 1);
                    }
                    data[i + 1] = (byte) dest;
                    data[i + 2] = (byte) (dest >>> 8);
                    data[i + 3] = (byte) (dest >>> 16);
                    int last = (dest >>> 24) & 0xFF;
                    data[i + 4] = (byte) (~(((last & 1) - 1)));
                    i += 5;
                    mask = 0;
                } else {
                    i++;
                    mask |= 1;
                    if (b4 == 0x00 || b4 == 0xFF) {
                        mask |= 0x10;
                    }
                }
            }
            int diff = i - prevPos;
            if (diff > 5) {
                mask = 0;
            } else {
                for (int k = 0; k < diff; k++) {
                    mask &= 0x77;
                    mask <<= 1;
                }
            }
            state = mask;
            return i;
        }
    }

    /** Streaming 4-stream BCJ2 decoder matching coder {@code 0303011b}. */
    private static final class Bcj2InputStream extends InputStream {
        private final InputStream in0;
        private final InputStream in1;
        private final InputStream in2;
        private final InputStream in3;
        private long outRem;
        private final short[] probs = new short[258];
        private long range = 0xFFFFFFFFL;
        private long code;
        private boolean inited;
        private int prevByte;
        private long nowPos;
        private final byte[] tail = new byte[4];
        private int tailOff = 4;

        Bcj2InputStream(InputStream in0, InputStream in1, InputStream in2, InputStream in3, long outSize) {
            this.in0 = in0;
            this.in1 = in1;
            this.in2 = in2;
            this.in3 = in3;
            this.outRem = outSize;
            Arrays.fill(probs, (short) 1024);
        }

        @Override public int read() throws IOException {
            byte[] b = new byte[1];
            int n = read(b, 0, 1);
            return n <= 0 ? -1 : (b[0] & 0xFF);
        }

        @Override public int read(byte[] dst, int off, int len) throws IOException {
            if (!inited) {
                code = 0;
                for (int i = 0; i < 5; i++) {
                    int b = in3.read();
                    code = ((code << 8) | (b < 0 ? 0 : b)) & 0xFFFFFFFFL;
                }
                inited = true;
            }
            int written = 0;
            while (written < len && outRem != 0) {
                if (tailOff < 4) {
                    dst[off + written++] = tail[tailOff++];
                    if (outRem > 0) outRem--;
                    continue;
                }
                int b = in0.read();
                if (b < 0) break;
                dst[off + written++] = (byte) b;
                if (outRem > 0) outRem--;
                nowPos++;

                int idx = -1;
                if (b == 0xE8) idx = 2 + prevByte;
                else if (b == 0xE9) idx = 1;
                else if (prevByte == 0x0F && (b & 0xF0) == 0x80) idx = 0;

                if (idx >= 0 && decodeRangeBit(idx) == 1) {
                    InputStream src = (b == 0xE8) ? in1 : in2;
                    int v0 = readExactU8(src);
                    int v1 = readExactU8(src);
                    int v2 = readExactU8(src);
                    int v3 = readExactU8(src);
                    int valBE = (v0 << 24) | (v1 << 16) | (v2 << 8) | v3;
                    int rel = valBE - (int) (nowPos + 4L);
                    nowPos += 4L;
                    tail[0] = (byte) rel;
                    tail[1] = (byte) (rel >>> 8);
                    tail[2] = (byte) (rel >>> 16);
                    tail[3] = (byte) (rel >>> 24);
                    tailOff = 0;
                    prevByte = tail[3] & 0xFF;
                } else {
                    prevByte = b;
                }
            }
            return written == 0 ? -1 : written;
        }

        private int decodeRangeBit(int idx) throws IOException {
            int p = probs[idx];
            long bound = (range >>> 11) * p;
            if (code < bound) {
                range = bound;
                probs[idx] = (short) (p + ((2048 - p) >>> 5));
                norm();
                return 0;
            }
            range -= bound;
            code -= bound;
            probs[idx] = (short) (p - (p >>> 5));
            norm();
            return 1;
        }

        private void norm() throws IOException {
            if (range < 0x01000000L) {
                int b = in3.read();
                range = (range << 8) & 0xFFFFFFFFL;
                code = ((code << 8) | (b < 0 ? 0 : b)) & 0xFFFFFFFFL;
            }
        }
    }

    private static final class BoundedStream extends InputStream {
        private final InputStream in;
        private long rem;

        BoundedStream(InputStream in, long limit) {
            this.in = in;
            this.rem = limit < 0 ? Long.MAX_VALUE : limit;
        }

        @Override public int read() throws IOException {
            if (rem <= 0) return -1;
            int r = in.read();
            if (r >= 0) rem--;
            return r;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (rem <= 0) return -1;
            int want = (int) Math.min(len, rem);
            int n = in.read(b, off, want);
            if (n > 0) rem -= n;
            return n;
        }
    }

    /* ==================== Utilities ==================== */

    private static int clampDictSize(long rawDict, long outSize) {
        long d = Math.max(4096L, rawDict);
        if (outSize > 0 && outSize < d) {
            d = Math.max(4096L, outSize + 4096L);
        }
        return (int) Math.min(d, MAX_DICT_ALLOC);
    }

    private static void verifyEntryCrc(EntryInfo entry, byte[] data) throws IOException {
        if (!entry.hasCrc) return;
        CRC32 crc = new CRC32();
        crc.update(data);
        if ((int) crc.getValue() != (int) entry.crc32) {
            throw new IOException(String.format(Locale.US,
                    "CRC32-Fehler f\u00FCr %s (got %08x want %08x)",
                    entry.path, (int) crc.getValue(), (int) entry.crc32));
        }
    }

    private static void skipExact(InputStream in, long n) throws IOException {
        byte[] discard = new byte[32768];
        long left = n;
        while (left > 0) {
            int want = (int) Math.min(discard.length, left);
            int r = in.read(discard, 0, want);
            if (r <= 0) throw new EOFException("Unerwartetes EOF beim Ueberspringen von " + left + " B");
            left -= r;
        }
    }

    private static void readFullyStream(InputStream in, byte[] dst) throws IOException {
        readFullyStream(in, dst, 0, dst.length);
    }

    private static void readFullyStream(InputStream in, byte[] dst, int off, int len) throws IOException {
        int got = 0;
        while (got < len) {
            int r = in.read(dst, off + got, len - got);
            if (r <= 0) throw new EOFException("Unerwartetes EOF (got " + got + " of " + len + ")");
            got += r;
        }
    }

    private static int readExactU8(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException("Stream EOF");
        return b;
    }

    private static int readU16BE(InputStream in) throws IOException {
        return (readExactU8(in) << 8) | readExactU8(in);
    }

    private static int u16le(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
    }

    private static int u32leInt(byte[] b, int o) {
        return (b[o] & 0xFF)
                | ((b[o + 1] & 0xFF) << 8)
                | ((b[o + 2] & 0xFF) << 16)
                | ((b[o + 3] & 0xFF) << 24);
    }

    private static long u32le(byte[] b, int o) {
        return u32leInt(b, o) & 0xFFFFFFFFL;
    }

    private static long u64le(byte[] b, int o) {
        return (u32le(b, o)) | (u32le(b, o + 4) << 32);
    }

    /* ==================== ZIP Method 0/8/14 (LZMA) Reader ==================== */

    public static List<ZipEntryRecord> inspectZipEntries(ByteSource src) throws IOException {
        long sz = src.size();
        int tailLen = (int) Math.min(sz, 65560L);
        byte[] tail = new byte[tailLen];
        src.readFully(sz - tailLen, tail, 0, tailLen);
        int eocdPos = -1;
        for (int i = tailLen - 22; i >= 0; i--) {
            if (tail[i] == 0x50 && tail[i + 1] == 0x4B && tail[i + 2] == 0x05 && tail[i + 3] == 0x06) {
                int cmtLen = u16le(tail, i + 20);
                if (i + 22 + cmtLen <= tailLen) { eocdPos = i; break; }
            }
        }
        if (eocdPos < 0) throw new MissingZipDirectoryException();
        long cdSize = u32le(tail, eocdPos + 12);
        long cdOff = u32le(tail, eocdPos + 16);
        if (cdSize > 64L * 1024 * 1024 || cdOff + cdSize > sz) {
            throw new IOException("Ung\u00FCltiges ZIP-Central-Directory");
        }
        byte[] cd = new byte[(int) cdSize];
        src.readFully(cdOff, cd, 0, cd.length);
        List<ZipEntryRecord> out = new ArrayList<>();
        int p = 0;
        while (p + 46 <= cd.length) {
            if (u32le(cd, p) != 0x02014B50L) break;
            ZipEntryRecord rec = new ZipEntryRecord();
            int flags = u16le(cd, p + 8);
            rec.method = u16le(cd, p + 10);
            rec.crc32 = u32le(cd, p + 16);
            rec.compSize = u32le(cd, p + 20);
            rec.uncompSize = u32le(cd, p + 24);
            int fnLen = u16le(cd, p + 28);
            int exLen = u16le(cd, p + 30);
            int cmLen = u16le(cd, p + 32);
            rec.localHeaderOffset = u32le(cd, p + 42);
            if (p + 46 + fnLen > cd.length) break;
            rec.name = new String(cd, p + 46, fnLen,
                    (flags & 0x0800) != 0 ? StandardCharsets.UTF_8 : StandardCharsets.UTF_8);
            rec.isDir = rec.name.endsWith("/");
            p += 46 + fnLen + exLen + cmLen;
            out.add(rec);
        }
        return out;
    }

    public static InputStream openZipEntryStream(ByteSource src, ZipEntryRecord rec) throws IOException {
        if (rec == null || rec.isDir || rec.uncompSize == 0) return new ByteArrayInputStream(new byte[0]);
        byte[] lh = new byte[30];
        src.readFully(rec.localHeaderOffset, lh, 0, 30);
        if (u32le(lh, 0) != 0x04034B50L) {
            throw new IOException("Ung\u00FCltiger ZIP-Local-Header f\u00FCr " + rec.name);
        }
        long dataOff = rec.localHeaderOffset + 30 + u16le(lh, 26) + u16le(lh, 28);
        if (rec.method == 0) {
            return src.openSlice(dataOff, rec.compSize);
        }
        if (rec.method == 8) {
            return new java.util.zip.InflaterInputStream(
                    src.openSlice(dataOff, rec.compSize),
                    new java.util.zip.Inflater(true));
        }
        if (rec.method == 14) {
            if (rec.compSize < 9) throw new IOException("ZIP Method-14 Header zu kurz: " + rec.name);
            byte[] hdr = new byte[4];
            src.readFully(dataOff, hdr, 0, 4);
            int propsSize = u16le(hdr, 2);
            if (propsSize < 5 || propsSize > 64 || 4L + propsSize > rec.compSize) {
                throw new IOException("Ung\u00FCltige ZIP Method-14 LZMA Props (" + propsSize + "): " + rec.name);
            }
            byte[] props = new byte[5];
            src.readFully(dataOff + 4, props, 0, 5);
            return new Lzma1InputStream(
                    src.openSlice(dataOff + 4 + propsSize, rec.compSize - 4 - propsSize),
                    props,
                    rec.uncompSize);
        }
        throw new IOException("Nicht unterst\u00FCtzte ZIP-Methode " + rec.method + " f\u00FCr " + rec.name);
    }

    public static byte[] readZipEntryBytes(ByteSource src, ZipEntryRecord rec, int maxBytes) throws IOException {
        if (rec == null || rec.isDir || rec.uncompSize == 0) return new byte[0];
        if (rec.uncompSize > maxBytes) {
            throw new IOException("ZIP-Eintrag zu gross (" + rec.uncompSize + " > " + maxBytes + "): " + rec.name);
        }
        byte[] out = new byte[(int) rec.uncompSize];
        try (InputStream in = openZipEntryStream(src, rec)) {
            int pos = 0;
            while (pos < out.length) {
                int r = in.read(out, pos, out.length - pos);
                if (r < 0) throw new EOFException("ZIP-Stream unerwartet beendet bei " + rec.name);
                pos += r;
            }
        }
        CRC32 crc = new CRC32();
        crc.update(out);
        if ((int) crc.getValue() != (int) rec.crc32) {
            throw new IOException(String.format(Locale.US,
                    "ZIP CRC32-Fehler f\u00FCr %s (got %08x want %08x)",
                    rec.name, (int) crc.getValue(), (int) rec.crc32));
        }
        return out;
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) return false;
        }
        return true;
    }

    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte v : b) sb.append(String.format(Locale.US, "%02x", v & 0xFF));
        return sb.toString();
    }
}
