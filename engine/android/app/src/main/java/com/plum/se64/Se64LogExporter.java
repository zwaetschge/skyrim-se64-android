package com.plum.se64;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Packages Skyrim SE64 diagnostic logs (diagnostic header, filtered driver.log tail,
 * newest stopdump-*.jsonl files, vk_driver_active.txt, and sanitized se64.env) into a
 * single GitHub-ready ZIP archive for Android SAF ACTION_CREATE_DOCUMENT export.
 */
final class Se64LogExporter {
    static final int CLIPBOARD_WINDOW_BYTES = 256 * 1024;
    static final int EXPORT_DRIVER_LOG_WINDOW_BYTES = 1024 * 1024;
    static final int MAX_STOPDUMPS = 3;
    static final long MAX_STOPDUMP_BYTES = 2L * 1024L * 1024L;

    static final class FilteredLog {
        final List<String> lines;
        final long totalFileBytes;
        final int omittedTeardownLines;

        FilteredLog(List<String> lines, long totalFileBytes, int omittedTeardownLines) {
            this.lines = lines;
            this.totalFileBytes = totalFileBytes;
            this.omittedTeardownLines = omittedTeardownLines;
        }
    }

    static final class ExportStats {
        long zipBytes;
        int stopdumpCount;
        boolean hasDriverLog;
    }

    private Se64LogExporter() {}

    static String suggestedZipFilename() {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
        return "skyrim-se64-logs-" + sdf.format(new Date()) + ".zip";
    }

    static List<File> findStopdumps(File runDir, int maxCount) {
        List<File> found = new ArrayList<>();
        if (runDir == null) return found;
        File[] searchDirs = new File[] { runDir, new File(runDir, "logs") };
        for (File dir : searchDirs) {
            if (!dir.isDirectory()) continue;
            File[] entries = dir.listFiles();
            if (entries == null) continue;
            for (File f : entries) {
                if (!f.isFile()) continue;
                String name = f.getName();
                if (name.startsWith("stopdump-") && name.endsWith(".jsonl") && f.length() > 0) {
                    found.add(f);
                }
            }
        }
        Collections.sort(found, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                int c = Long.compare(b.lastModified(), a.lastModified());
                if (c != 0) return c;
                return b.getName().compareTo(a.getName());
            }
        });
        if (maxCount > 0 && found.size() > maxCount) {
            return new ArrayList<>(found.subList(0, maxCount));
        }
        return found;
    }

    static FilteredLog readFilteredDriverLog(File logFile, int maxWindowBytes) throws IOException {
        if (logFile == null || !logFile.isFile() || logFile.length() <= 0) {
            return new FilteredLog(Collections.<String>emptyList(), 0, 0);
        }
        long len = logFile.length();
        int window = (int) Math.min(len, maxWindowBytes);
        byte[] buf = new byte[window];
        try (RandomAccessFile raf = new RandomAccessFile(logFile, "r")) {
            raf.seek(len - window);
            raf.readFully(buf);
        }
        String text = new String(buf, StandardCharsets.UTF_8);
        String[] rawLines = text.split("\r?\n");
        List<String> filtered = new ArrayList<>(rawLines.length);
        int omittedBurst = 0;
        int totalOmitted = 0;
        for (int i = (len > window ? 1 : 0); i < rawLines.length; i++) {
            String ln = rawLines[i];
            boolean spam = ln.startsWith("original_VirtualFree ")
                    || ln.startsWith("original_DeleteCriticalSection ");
            if (spam) {
                omittedBurst++;
                totalOmitted++;
                continue;
            }
            if (omittedBurst > 0) {
                filtered.add("[... " + omittedBurst + " VirtualFree/DeleteCriticalSection teardown lines omitted ...]");
                omittedBurst = 0;
            }
            filtered.add(ln);
        }
        if (omittedBurst > 0) {
            filtered.add("[... " + omittedBurst + " VirtualFree/DeleteCriticalSection teardown lines omitted ...]");
        }
        return new FilteredLog(filtered, len, totalOmitted);
    }

    static boolean hasExportableLogs(File runDir) {
        if (runDir == null) return false;
        File drv = new File(runDir, "logs/driver.log");
        if (drv.isFile() && drv.length() > 0) return true;
        return !findStopdumps(runDir, 1).isEmpty();
    }

    static ExportStats writeGitHubLogZip(OutputStream out, String diagnosticHeader, File runDir) throws IOException {
        ExportStats stats = new ExportStats();
        File driverLog = new File(runDir, "logs/driver.log");
        List<File> stopdumps = findStopdumps(runDir, MAX_STOPDUMPS);
        FilteredLog fl = readFilteredDriverLog(driverLog, EXPORT_DRIVER_LOG_WINDOW_BYTES);
        stats.hasDriverLog = fl.totalFileBytes > 0;
        stats.stopdumpCount = stopdumps.size();

        CountingOutputStream counter = new CountingOutputStream(out);
        try (ZipOutputStream zos = new ZipOutputStream(counter)) {
            StringBuilder summary = new StringBuilder();
            if (diagnosticHeader != null && !diagnosticHeader.isEmpty()) {
                summary.append(diagnosticHeader);
                if (!diagnosticHeader.endsWith("\n")) summary.append('\n');
            }
            summary.append("Included stopdumps: ").append(stopdumps.size());
            if (!stopdumps.isEmpty()) {
                summary.append(" (");
                for (int i = 0; i < stopdumps.size(); i++) {
                    if (i > 0) summary.append(", ");
                    summary.append(stopdumps.get(i).getName());
                }
                summary.append(')');
            }
            summary.append('\n');
            if (stats.hasDriverLog) {
                summary.append(String.format(Locale.US,
                        "=== driver.log (filtered tail, %.1f KB total, %d teardown lines collapsed) ===\n",
                        fl.totalFileBytes / 1024.0, fl.omittedTeardownLines));
                for (int i = 0; i < fl.lines.size(); i++) {
                    if (i > 0) summary.append('\n');
                    summary.append(fl.lines.get(i));
                }
                summary.append('\n');
            } else {
                summary.append("=== driver.log not present ===\n");
            }
            putBytesEntry(zos, "diagnostics-and-driver-log.txt",
                    summary.toString().getBytes(StandardCharsets.UTF_8));

            for (File sd : stopdumps) {
                putFileEntryCapped(zos, "stopdumps/" + sd.getName(), sd, MAX_STOPDUMP_BYTES);
            }

            File vkStatus = new File(runDir, "logs/vk_driver_active.txt");
            if (vkStatus.isFile() && vkStatus.length() > 0) {
                putFileEntryCapped(zos, "vk_driver_active.txt", vkStatus, 64 * 1024);
            }

            File envFile = new File(runDir, "se64.env");
            if (envFile.isFile() && envFile.length() > 0 && envFile.length() <= 128 * 1024) {
                String envRaw = readSmallUtf8(envFile);
                String envSafe = sanitizeEnvText(envRaw);
                putBytesEntry(zos, "se64.env", envSafe.getBytes(StandardCharsets.UTF_8));
            }
        }
        stats.zipBytes = counter.count;
        return stats;
    }

    private static void putBytesEntry(ZipOutputStream zos, String name, byte[] data) throws IOException {
        ZipEntry ze = new ZipEntry(name);
        ze.setSize(data.length);
        zos.putNextEntry(ze);
        zos.write(data);
        zos.closeEntry();
    }

    private static void putFileEntryCapped(ZipOutputStream zos, String name, File f, long maxBytes) throws IOException {
        ZipEntry ze = new ZipEntry(name);
        zos.putNextEntry(ze);
        long remaining = Math.min(f.length(), maxBytes);
        byte[] buf = new byte[16384];
        try (BufferedInputStream bis = new BufferedInputStream(new FileInputStream(f))) {
            while (remaining > 0) {
                int toRead = (int) Math.min(buf.length, remaining);
                int r = bis.read(buf, 0, toRead);
                if (r <= 0) break;
                zos.write(buf, 0, r);
                remaining -= r;
            }
        }
        if (f.length() > maxBytes) {
            byte[] note = ("\n{\"record\":\"truncated\",\"original_bytes\":" + f.length() + "}\n")
                    .getBytes(StandardCharsets.UTF_8);
            zos.write(note);
        }
        zos.closeEntry();
    }

    private static String readSmallUtf8(File f) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream((int) f.length());
        byte[] buf = new byte[4096];
        try (FileInputStream fis = new FileInputStream(f)) {
            int r;
            while ((r = fis.read(buf)) > 0) baos.write(buf, 0, r);
        }
        return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }

    static String sanitizeEnvText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        for (String line : raw.split("\r?\n")) {
            String upper = line.toUpperCase(Locale.US);
            int eq = line.indexOf('=');
            if (eq > 0 && (upper.contains("TOKEN=") || upper.contains("PASSWORD=") || upper.contains("SECRET="))) {
                out.append(line.substring(0, eq + 1)).append("<redacted>\n");
            } else {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    private static final class CountingOutputStream extends OutputStream {
        private final OutputStream delegate;
        long count;

        CountingOutputStream(OutputStream delegate) {
            this.delegate = delegate;
        }

        @Override
        public void write(int b) throws IOException {
            delegate.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            delegate.write(b, off, len);
            count += len;
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
        }
    }
}
