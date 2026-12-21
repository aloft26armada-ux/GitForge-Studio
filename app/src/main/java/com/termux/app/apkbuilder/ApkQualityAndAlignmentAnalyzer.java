package com.termux.app.apkbuilder;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * APK / AAB Size Breakdown & Android 15+ 16 KB ELF Page-Alignment Analyzer.
 *
 * Inspects built artifacts without requiring external `readelf` or `zipalign` binaries:
 *  1. Computes compressed & uncompressed byte totals across DEX, Native Libs, Resources, Assets, and Other.
 *  2. Identifies the top largest files and per-ABI native library footprints.
 *  3. Parses ELF32/ELF64 headers & PT_LOAD program headers directly from every `.so` inside the archive
 *     to verify 16 KB (16384-byte) `p_align` compliance and checks ZIP local-header data offsets for STORED `.so` files.
 *  4. Surfaces actionable Play Store & security pre-flight warnings (debuggable, cleartext, 32-bit only, emulator ABIs).
 */
public final class ApkQualityAndAlignmentAnalyzer {

    public static final long PAGE_SIZE_16KB = 16384L;
    private static final int PT_LOAD = 1;
    private static final int MAX_TOP_FILES = 12;

    private static final class EntrySize {
        final String path;
        final String category;
        final long compressedBytes;
        final long uncompressedBytes;

        EntrySize(String path, String category, long compressedBytes, long uncompressedBytes) {
            this.path = path;
            this.category = category;
            this.compressedBytes = compressedBytes;
            this.uncompressedBytes = uncompressedBytes;
        }
    }

    public static final class ElfAlignmentResult {
        public final boolean validElf;
        public final boolean is64Bit;
        public final long minPtLoadAlign;
        public final int ptLoadCount;
        public final boolean aligned16Kb;
        public final String note;

        public ElfAlignmentResult(boolean validElf, boolean is64Bit, long minPtLoadAlign,
                                  int ptLoadCount, boolean aligned16Kb, @NonNull String note) {
            this.validElf = validElf;
            this.is64Bit = is64Bit;
            this.minPtLoadAlign = minPtLoadAlign;
            this.ptLoadCount = ptLoadCount;
            this.aligned16Kb = aligned16Kb;
            this.note = note;
        }
    }

    private ApkQualityAndAlignmentAnalyzer() {
    }

    @NonNull
    public static JSONObject analyze(@NonNull File artifactFile,
                                     @NonNull String artifactType,
                                     @Nullable PackageInfo packageInfo) {
        JSONObject report = new JSONObject();
        try {
            if (!artifactFile.isFile() || artifactFile.length() == 0) {
                return report.put("ok", false).put("error", "Artifact file missing or empty");
            }

            long totalArchiveBytes = artifactFile.length();
            Map<String, Long> compByCat = new LinkedHashMap<>();
            Map<String, Long> rawByCat = new LinkedHashMap<>();
            Map<String, Integer> countByCat = new LinkedHashMap<>();
            String[] cats = new String[]{"dex", "native_libs", "resources", "assets", "other"};
            for (String c : cats) {
                compByCat.put(c, 0L);
                rawByCat.put(c, 0L);
                countByCat.put(c, 0);
            }

            Map<String, Long> abiCompBytes = new LinkedHashMap<>();
            Map<String, Integer> abiLibCounts = new LinkedHashMap<>();
            List<EntrySize> allEntries = new ArrayList<>();
            JSONArray nativeLibsArr = new JSONArray();

            // Pre-scan ZIP central directory offsets for STORED .so 16 KB alignment check
            Map<String, Long> zipDataOffsets = "apk".equalsIgnoreCase(artifactType)
                ? readZipEntryDataOffsets(artifactFile)
                : Collections.emptyMap();

            int dexCount = 0;
            int nativeLibCount = 0;
            int aligned16KbCount = 0;
            int unaligned16KbCount = 0;
            int zipUnaligned16KbCount = 0;
            boolean resourcesArscCompressed = false;

            try (ZipFile zf = new ZipFile(artifactFile)) {
                Enumeration<? extends ZipEntry> en = zf.entries();
                while (en.hasMoreElements()) {
                    ZipEntry e = en.nextElement();
                    if (e.isDirectory()) continue;
                    String name = e.getName();
                    long rawSize = Math.max(0L, e.getSize());
                    long compSize = e.getCompressedSize() >= 0L ? e.getCompressedSize() : rawSize;

                    String cat = classifyCategory(name);
                    compByCat.put(cat, compByCat.get(cat) + compSize);
                    rawByCat.put(cat, rawByCat.get(cat) + rawSize);
                    countByCat.put(cat, countByCat.get(cat) + 1);
                    allEntries.add(new EntrySize(name, cat, compSize, rawSize));

                    if ("dex".equals(cat)) dexCount++;
                    if ("resources.arsc".equalsIgnoreCase(name) && e.getMethod() != ZipEntry.STORED) {
                        resourcesArscCompressed = true;
                    }

                    if ("native_libs".equals(cat) && name.toLowerCase(Locale.US).endsWith(".so")) {
                        nativeLibCount++;
                        String abi = extractAbiFromPath(name);
                        abiCompBytes.put(abi, abiCompBytes.getOrDefault(abi, 0L) + compSize);
                        abiLibCounts.put(abi, abiLibCounts.getOrDefault(abi, 0) + 1);

                        ElfAlignmentResult elf = inspectElfFromStream(zf.getInputStream(e));
                        boolean isStored = e.getMethod() == ZipEntry.STORED;
                        Long dataOff = zipDataOffsets.get(name);
                        boolean zipAligned16k = !isStored || dataOff == null || (dataOff % PAGE_SIZE_16KB == 0L);

                        boolean is64BitAbi = "arm64-v8a".equals(abi) || "x86_64".equals(abi) || "riscv64".equals(abi);
                        boolean pass16k = !is64BitAbi || (elf.aligned16Kb && zipAligned16k);
                        if (is64BitAbi) {
                            if (pass16k) aligned16KbCount++;
                            else unaligned16KbCount++;
                            if (isStored && !zipAligned16k) zipUnaligned16KbCount++;
                        }

                        nativeLibsArr.put(new JSONObject()
                            .put("path", name)
                            .put("name", name.contains("/") ? name.substring(name.lastIndexOf('/') + 1) : name)
                            .put("abi", abi)
                            .put("is_64bit_abi", is64BitAbi)
                            .put("compressed_bytes", compSize)
                            .put("uncompressed_bytes", rawSize)
                            .put("stored", isStored)
                            .put("elf_valid", elf.validElf)
                            .put("elf_64bit", elf.is64Bit)
                            .put("min_pt_load_align", elf.minPtLoadAlign)
                            .put("elf_aligned_16kb", elf.aligned16Kb)
                            .put("zip_offset", dataOff != null ? dataOff.longValue() : -1L)
                            .put("zip_aligned_16kb", zipAligned16k)
                            .put("pass_16kb", pass16k)
                            .put("note", elf.note));
                    }
                }
            }

            long totalCompEntries = 0L;
            for (long v : compByCat.values()) totalCompEntries += v;
            long denom = Math.max(1L, totalCompEntries);

            JSONArray breakdownArr = new JSONArray();
            Map<String, String> labels = new LinkedHashMap<>();
            labels.put("dex", "DEX Bytecode");
            labels.put("native_libs", "Native .so Libs");
            labels.put("resources", "Resources & Manifest");
            labels.put("assets", "Assets");
            labels.put("other", "Meta & Other");
            for (String c : cats) {
                long cb = compByCat.get(c);
                long rb = rawByCat.get(c);
                double pct = Math.round((cb * 1000.0) / denom) / 10.0;
                breakdownArr.put(new JSONObject()
                    .put("id", c)
                    .put("label", labels.get(c))
                    .put("compressed_bytes", cb)
                    .put("uncompressed_bytes", rb)
                    .put("file_count", countByCat.get(c))
                    .put("percent", pct));
            }

            allEntries.sort(Comparator.comparingLong((EntrySize a) -> a.compressedBytes).reversed());
            JSONArray topFilesArr = new JSONArray();
            for (int i = 0; i < Math.min(MAX_TOP_FILES, allEntries.size()); i++) {
                EntrySize es = allEntries.get(i);
                topFilesArr.put(new JSONObject()
                    .put("path", es.path)
                    .put("category", es.category)
                    .put("compressed_bytes", es.compressedBytes)
                    .put("uncompressed_bytes", es.uncompressedBytes)
                    .put("percent", Math.round((es.compressedBytes * 1000.0) / denom) / 10.0));
            }

            JSONArray abisArr = new JSONArray();
            for (Map.Entry<String, Long> ab : abiCompBytes.entrySet()) {
                abisArr.put(new JSONObject()
                    .put("abi", ab.getKey())
                    .put("lib_count", abiLibCounts.getOrDefault(ab.getKey(), 0))
                    .put("compressed_bytes", ab.getValue()));
            }

            String page16Status;
            if (aligned16KbCount == 0 && unaligned16KbCount == 0) {
                page16Status = "NO_64BIT_LIBS";
            } else if (unaligned16KbCount == 0) {
                page16Status = "PASS";
            } else {
                page16Status = "FAIL";
            }

            // Build actionable quality & security warnings
            JSONArray warnings = new JSONArray();
            if ("FAIL".equals(page16Status)) {
                warnings.put(new JSONObject()
                    .put("severity", "HIGH")
                    .put("code", "PAGE_16KB_UNALIGNED")
                    .put("title", unaligned16KbCount + " native 64-bit .so librar" + (unaligned16KbCount == 1 ? "y is" : "ies are") + " not 16 KB page-aligned")
                    .put("detail", "Android 15+ / Google Play requires 16 KB ELF LOAD alignment (-Wl,-z,max-page-size=16384)"
                        + (zipUnaligned16KbCount > 0 ? " and 16 KB ZIP alignment (zipalign -P 16)." : ".")));
            }
            if (abiCompBytes.containsKey("armeabi-v7a") && !abiCompBytes.containsKey("arm64-v8a")) {
                warnings.put(new JSONObject()
                    .put("severity", "HIGH")
                    .put("code", "MISSING_ARM64")
                    .put("title", "Missing arm64-v8a native libraries")
                    .put("detail", "Artifact ships 32-bit armeabi-v7a without 64-bit arm64-v8a, which modern Android devices and Google Play reject."));
            }
            if ("apk".equalsIgnoreCase(artifactType) && (abiCompBytes.containsKey("x86") || abiCompBytes.containsKey("x86_64")) && abiCompBytes.size() > 1) {
                warnings.put(new JSONObject()
                    .put("severity", "WARN")
                    .put("code", "EMULATOR_ABIS_BUNDLED")
                    .put("title", "Emulator ABIs (x86/x86_64) bundled in APK")
                    .put("detail", "Use ABI splits or build an AAB / arm64-only Debug build to significantly shrink APK size."));
            }

            boolean isDebuggable = false;
            boolean usesCleartext = false;
            boolean isTestOnly = false;
            if (packageInfo != null && packageInfo.applicationInfo != null) {
                int appFlags = packageInfo.applicationInfo.flags;
                isDebuggable = (appFlags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
                usesCleartext = (appFlags & ApplicationInfo.FLAG_USES_CLEARTEXT_TRAFFIC) != 0;
                isTestOnly = (appFlags & ApplicationInfo.FLAG_TEST_ONLY) != 0;
            }
            if (isTestOnly) {
                warnings.put(new JSONObject()
                    .put("severity", "HIGH")
                    .put("code", "TEST_ONLY_APK")
                    .put("title", "APK has android:testOnly=\"true\" flag")
                    .put("detail", "Android Package Installer rejects testOnly APKs as 'package appears to be invalid'. Remove android:testOnly or build with -Pandroid.injected.testOnly=false."));
            }
            if (resourcesArscCompressed) {
                warnings.put(new JSONObject()
                    .put("severity", "HIGH")
                    .put("code", "RESOURCES_ARSC_COMPRESSED")
                    .put("title", "resources.arsc is compressed (not STORED)")
                    .put("detail", "Android 11+ (targetSdk 30+) requires uncompressed 4-byte aligned resources.arsc; compressed resources.arsc causes 'package appears to be invalid'."));
            }
            if (isDebuggable) {
                warnings.put(new JSONObject()
                    .put("severity", "INFO")
                    .put("code", "DEBUGGABLE_APK")
                    .put("title", "Debuggable flag enabled")
                    .put("detail", "Normal for Debug builds; build a Release APK/AAB before publishing."));
            }
            if (usesCleartext) {
                warnings.put(new JSONObject()
                    .put("severity", "WARN")
                    .put("code", "CLEARTEXT_TRAFFIC")
                    .put("title", "Cleartext HTTP traffic allowed")
                    .put("detail", "Consider restricting cleartext traffic to 127.0.0.1 via network_security_config.xml."));
            }
            if (dexCount > 4) {
                warnings.put(new JSONObject()
                    .put("severity", "INFO")
                    .put("code", "MULTI_DEX_HIGH")
                    .put("title", dexCount + " DEX files detected")
                    .put("detail", "Enable R8 minification (minifyEnabled true) in release builds to shrink DEX count and size."));
            }

            report.put("ok", true)
                .put("archive_bytes", totalArchiveBytes)
                .put("dex_count", dexCount)
                .put("native_lib_count", nativeLibCount)
                .put("is_debuggable", isDebuggable)
                .put("uses_cleartext", usesCleartext)
                .put("is_test_only", isTestOnly)
                .put("resources_arsc_compressed", resourcesArscCompressed)
                .put("page_16kb_status", page16Status)
                .put("page_16kb_aligned_count", aligned16KbCount)
                .put("page_16kb_unaligned_count", unaligned16KbCount)
                .put("size_breakdown", breakdownArr)
                .put("abis", abisArr)
                .put("native_libs", nativeLibsArr)
                .put("top_files", topFilesArr)
                .put("warnings", warnings);
        } catch (Throwable t) {
            try {
                report.put("ok", false).put("error", t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
            } catch (Exception ignored) {
            }
        }
        return report;
    }

    @NonNull
    public static String classifyCategory(@NonNull String entryPath) {
        String low = entryPath.toLowerCase(Locale.US);
        if (low.endsWith(".dex")) return "dex";
        if (low.startsWith("lib/") || low.startsWith("base/lib/") || low.endsWith(".so")) return "native_libs";
        if (low.startsWith("assets/") || low.startsWith("base/assets/")) return "assets";
        if (low.startsWith("res/") || low.startsWith("base/res/")
                || low.equals("resources.arsc") || low.equals("base/resources.pb")
                || low.equals("androidmanifest.xml") || low.equals("base/manifest/androidmanifest.xml")) {
            return "resources";
        }
        return "other";
    }

    @NonNull
    public static String extractAbiFromPath(@NonNull String entryPath) {
        String norm = entryPath.replace('\\', '/');
        int idx = norm.indexOf("lib/");
        if (idx >= 0) {
            String rest = norm.substring(idx + 4);
            int slash = rest.indexOf('/');
            if (slash > 0) return rest.substring(0, slash);
        }
        return "unknown";
    }

    /**
     * Parses ELF32 / ELF64 headers and all PT_LOAD program headers directly from a `.so` stream
     * to determine the minimum `p_align` value and 16 KB page-size compliance.
     */
    @NonNull
    public static ElfAlignmentResult inspectElfFromStream(@NonNull InputStream is) {
        try (InputStream in = is) {
            // Read up to 64 KB (more than enough for ELF header + program header table)
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while (baos.size() < 65536 && (n = in.read(buf, 0, Math.min(buf.length, 65536 - baos.size()))) > 0) {
                baos.write(buf, 0, n);
            }
            return inspectElfBytes(baos.toByteArray());
        } catch (Exception e) {
            return new ElfAlignmentResult(false, false, 0L, 0, false, "Read error: " + e.getMessage());
        }
    }

    @NonNull
    public static ElfAlignmentResult inspectElfBytes(@NonNull byte[] data) {
        if (data.length < 52 || data[0] != 0x7f || data[1] != 'E' || data[2] != 'L' || data[3] != 'F') {
            return new ElfAlignmentResult(false, false, 0L, 0, false, "Not an ELF binary");
        }
        int eiClass = data[4] & 0xff; // 1 = ELF32, 2 = ELF64
        int eiData = data[5] & 0xff;  // 1 = little-endian, 2 = big-endian
        if ((eiClass != 1 && eiClass != 2) || (eiData != 1 && eiData != 2)) {
            return new ElfAlignmentResult(false, false, 0L, 0, false, "Unsupported ELF class/endianness");
        }
        boolean is64 = (eiClass == 2);
        ByteBuffer bb = ByteBuffer.wrap(data).order(eiData == 1 ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);

        long phOff;
        int phEntSize;
        int phNum;
        if (is64) {
            if (data.length < 64) {
                return new ElfAlignmentResult(false, true, 0L, 0, false, "Truncated ELF64 header");
            }
            phOff = bb.getLong(32);
            phEntSize = bb.getShort(54) & 0xffff;
            phNum = bb.getShort(56) & 0xffff;
        } else {
            phOff = bb.getInt(28) & 0xffffffffL;
            phEntSize = bb.getShort(42) & 0xffff;
            phNum = bb.getShort(44) & 0xffff;
        }

        if (phOff <= 0 || phEntSize < (is64 ? 56 : 32) || phNum <= 0) {
            return new ElfAlignmentResult(true, is64, 0L, 0, false, "No ELF program headers");
        }

        long minAlign = Long.MAX_VALUE;
        int loadCount = 0;
        for (int i = 0; i < phNum; i++) {
            long offL = phOff + (long) i * phEntSize;
            if (offL + phEntSize > data.length) break;
            int off = (int) offL;
            int pType = bb.getInt(off);
            if (pType != PT_LOAD) continue;
            loadCount++;
            long pAlign = is64 ? bb.getLong(off + 48) : (bb.getInt(off + 28) & 0xffffffffL);
            if (pAlign < minAlign) minAlign = pAlign;
        }

        if (loadCount == 0) {
            return new ElfAlignmentResult(true, is64, 0L, 0, false, "No PT_LOAD segments found");
        }
        boolean aligned16k = (minAlign >= PAGE_SIZE_16KB) && ((minAlign % PAGE_SIZE_16KB) == 0L);
        String note = aligned16k
            ? ("ELF " + (is64 ? "64" : "32") + " PT_LOAD aligned (" + (minAlign / 1024L) + " KB)")
            : ("ELF " + (is64 ? "64" : "32") + " PT_LOAD only " + minAlign + " B (< 16 KB)");
        return new ElfAlignmentResult(true, is64, minAlign, loadCount, aligned16k, note);
    }

    /**
     * Parses the ZIP End-Of-Central-Directory and Central Directory headers to compute exact
     * file-data start offsets for `.so` entries inside an APK (needed to verify 16 KB ZIP offset alignment).
     */
    @NonNull
    public static Map<String, Long> readZipEntryDataOffsets(@NonNull File zipFile) {
        Map<String, Long> offsets = new HashMap<>();
        try (RandomAccessFile raf = new RandomAccessFile(zipFile, "r")) {
            long fileLen = raf.length();
            if (fileLen < 22) return offsets;
            int searchLen = (int) Math.min(fileLen, 65557L);
            byte[] tail = new byte[searchLen];
            raf.seek(fileLen - searchLen);
            raf.readFully(tail);

            int eocdPos = -1;
            for (int i = searchLen - 22; i >= 0; i--) {
                if (tail[i] == 0x50 && tail[i + 1] == 0x4b && tail[i + 2] == 0x05 && tail[i + 3] == 0x06) {
                    eocdPos = i;
                    break;
                }
            }
            if (eocdPos < 0) return offsets;
            ByteBuffer eocd = ByteBuffer.wrap(tail, eocdPos, 22).order(ByteOrder.LITTLE_ENDIAN);
            int totalEntries = eocd.getShort(10) & 0xffff;
            long cdSize = eocd.getInt(12) & 0xffffffffL;
            long cdOffset = eocd.getInt(16) & 0xffffffffL;
            if (cdOffset < 0 || cdOffset + cdSize > fileLen || cdSize > 16L * 1024L * 1024L) {
                return offsets;
            }

            byte[] cd = new byte[(int) cdSize];
            raf.seek(cdOffset);
            raf.readFully(cd);
            ByteBuffer cdb = ByteBuffer.wrap(cd).order(ByteOrder.LITTLE_ENDIAN);

            int pos = 0;
            byte[] lfhBuf = new byte[30];
            for (int i = 0; i < totalEntries && pos + 46 <= cd.length; i++) {
                if (cdb.getInt(pos) != 0x02014b50) break;
                int nameLen = cdb.getShort(pos + 28) & 0xffff;
                int extraLen = cdb.getShort(pos + 30) & 0xffff;
                int commentLen = cdb.getShort(pos + 32) & 0xffff;
                long localHdrOff = cdb.getInt(pos + 42) & 0xffffffffL;
                if (pos + 46 + nameLen > cd.length) break;
                String name = new String(cd, pos + 46, nameLen, StandardCharsets.UTF_8);
                pos += 46 + nameLen + extraLen + commentLen;

                if (name.toLowerCase(Locale.US).endsWith(".so") && localHdrOff + 30 <= fileLen) {
                    raf.seek(localHdrOff);
                    raf.readFully(lfhBuf);
                    ByteBuffer lfh = ByteBuffer.wrap(lfhBuf).order(ByteOrder.LITTLE_ENDIAN);
                    if (lfh.getInt(0) == 0x04034b50) {
                        int lNameLen = lfh.getShort(26) & 0xffff;
                        int lExtraLen = lfh.getShort(28) & 0xffff;
                        offsets.put(name, localHdrOff + 30L + lNameLen + lExtraLen);
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return offsets;
    }
}
