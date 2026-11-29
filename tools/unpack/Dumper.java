package com.aicode.unpack;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

/**
 * 以 root 身份运行（app_process + 本 dex），扫描目标进程内存里的 DEX。
 *
 * 用法：CLASSPATH=/data/local/tmp/aicode_dumper.dex app_process /system/bin \
 *        com.aicode.unpack.Dumper <pid> <outDir>
 *
 * 原理与 frida-dexdump 的浅层扫描相同：遍历 /proc/<pid>/maps 的可读区间，
 * 按 "dex\n03x" 魔数 + header_size=0x70 + endian_tag=0x12345678 + file_size 合理性校验，
 * 命中后按 header 里的 file_size 整块 dump，MD5 去重。不做指令抽取修复（那是壳专用处理）。
 */
public final class Dumper {

    private static final long MAX_REGION = 256L * 1024 * 1024;
    private static final long MAX_TOTAL = 1024L * 1024 * 1024;
    private static final int CHUNK = 1 << 20;
    private static final int MAX_DEX = 64 * 1024 * 1024;

    public static void main(String[] args) {
        if (args.length < 2) {
            System.out.println("USAGE: Dumper <pid> <outDir>");
            return;
        }
        int pid = 0;
        try {
            pid = Integer.parseInt(args[0].trim());
        } catch (Throwable t) {
            System.out.println("BAD_PID");
            return;
        }
        File outDir = new File(args[1]);
        if (!outDir.exists() && !outDir.mkdirs()) {
            System.out.println("BAD_OUT_DIR");
            return;
        }

        Map<String, Boolean> seen = new HashMap<String, Boolean>();
        long scanned = 0;
        int dumped = 0;
        int candidates = 0;

        RandomAccessFile mem = null;
        BufferedReader maps = null;
        try {
            mem = new RandomAccessFile("/proc/" + pid + "/mem", "r");
            maps = new BufferedReader(new FileReader("/proc/" + pid + "/maps"));
            String line;
            while ((line = maps.readLine()) != null) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length < 2) continue;
                String perms = parts[1];
                if (perms.length() < 4 || perms.charAt(0) != 'r') continue;
                String range = parts[0];
                int dash = range.indexOf('-');
                if (dash <= 0) continue;
                long start, end;
                try {
                    start = Long.parseLong(range.substring(0, dash), 16);
                    end = Long.parseLong(range.substring(dash + 1), 16);
                } catch (Throwable t) {
                    continue;
                }
                long size = end - start;
                if (size <= 0 || size > MAX_REGION) continue;
                String path = parts.length >= 6 ? parts[5] : "";
                if (path.startsWith("/system") || path.startsWith("/apex")
                        || path.startsWith("/vendor") || path.startsWith("/product")
                        || path.startsWith("/data/dalvik-cache")) {
                    continue;
                }
                if (scanned > MAX_TOTAL) break;
                scanned += size;

                for (long pos = start; pos < end; pos += CHUNK) {
                    int len = (int) Math.min(CHUNK, end - pos);
                    byte[] buf = new byte[len];
                    try {
                        mem.seek(pos);
                        int got = 0;
                        while (got < len) {
                            int r = mem.read(buf, got, len - got);
                            if (r <= 0) break;
                            got += r;
                        }
                        if (got < 0x70) continue;
                        len = got;
                    } catch (Throwable t) {
                        break;
                    }

                    for (int i = 0; i + 0x70 <= len; i++) {
                        if (!(buf[i] == 'd' && buf[i + 1] == 'e' && buf[i + 2] == 'x'
                                && buf[i + 3] == '\n' && buf[i + 4] == '0'
                                && buf[i + 5] == '3')) {
                            continue;
                        }
                        char v = (char) buf[i + 6];
                        if (v < '0' || v > '9') continue;

                        int fileSize = le32(buf, i + 0x20);
                        int headerSize = le32(buf, i + 0x24);
                        int endian = le32(buf, i + 0x28);
                        if (headerSize != 0x70 || endian != 0x12345678) continue;
                        if (fileSize < 0x70 || fileSize > MAX_DEX) continue;

                        long addr = pos + i;
                        if (addr + fileSize > end) continue;
                        candidates++;

                        byte[] dex = new byte[fileSize];
                        try {
                            mem.seek(addr);
                            int got = 0;
                            while (got < fileSize) {
                                int r = mem.read(dex, got, fileSize - got);
                                if (r <= 0) break;
                                got += r;
                            }
                            if (got != fileSize) continue;
                        } catch (Throwable t) {
                            continue;
                        }

                        String md5;
                        try {
                            md5 = md5(dex);
                        } catch (Throwable t) {
                            continue;
                        }
                        if (seen.containsKey(md5)) continue;
                        seen.put(md5, Boolean.TRUE);

                        dumped++;
                        File f = new File(outDir, String.format("classes_%02d.dex", dumped));
                        FileOutputStream fos = null;
                        try {
                            fos = new FileOutputStream(f);
                            fos.write(dex);
                            fos.flush();
                        } catch (Throwable t) {
                            System.out.println("WRITE_FAIL " + f.getAbsolutePath() + " " + t);
                        } finally {
                            if (fos != null) try { fos.close(); } catch (Throwable ignored) { }
                        }
                        System.out.println("DUMP " + f.getName() + " size=" + fileSize
                                + " addr=0x" + Long.toHexString(addr) + " md5=" + md5);
                    }
                }
            }
        } catch (Throwable t) {
            System.out.println("ERROR " + t);
        } finally {
            if (maps != null) try { maps.close(); } catch (Throwable ignored) { }
            if (mem != null) try { mem.close(); } catch (Throwable ignored) { }
        }
        System.out.println("RESULT dumped=" + dumped + " candidates=" + candidates
                + " scannedMB=" + (scanned / (1024 * 1024)));
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private static String md5(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] d = md.digest(data);
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte x : d) sb.append(String.format("%02x", x));
        return sb.toString();
    }
}
