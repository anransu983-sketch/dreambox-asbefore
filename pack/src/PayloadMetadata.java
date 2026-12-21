package dev.flycat.loader;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class PayloadMetadata {
    static final int MAGIC = 0x59445831;
    static final int VERSION = 2;
    static final String METADATA_ENTRY = "assets/loader/payload.bin";

    final String id;
    final String originalApplication;
    final String originalComponentFactory;
    final List<DexEntry> dexEntries;
    final List<NativeEntry> nativeEntries;

    private PayloadMetadata(
            String id,
            String originalApplication,
            String originalComponentFactory,
            List<DexEntry> dexEntries,
            List<NativeEntry> nativeEntries
    ) {
        this.id = id;
        this.originalApplication = originalApplication;
        this.originalComponentFactory = originalComponentFactory;
        this.dexEntries = Collections.unmodifiableList(dexEntries);
        this.nativeEntries = Collections.unmodifiableList(nativeEntries);
    }

    static PayloadMetadata read(InputStream input) throws IOException {
        DataInputStream data = new DataInputStream(input);
        if (data.readInt() != MAGIC) {
            throw new IOException("Invalid loader payload magic");
        }
        int version = data.readInt();
        if (version != VERSION) {
            throw new IOException("Unsupported loader payload version: " + version);
        }
        String id = requirePathSegment(data.readUTF(), "id");
        String originalApplication = data.readUTF();
        String originalComponentFactory = data.readUTF();
        int count = data.readInt();
        if (count < 1 || count > 100) {
            throw new IOException("Invalid payload DEX count: " + count);
        }
        List<DexEntry> entries = new ArrayList<>(count);
        Set<String> dexOutputNames = new HashSet<>();
        for (int i = 0; i < count; i++) {
            String assetName = data.readUTF();
            String outputName = requirePathSegment(data.readUTF(), "dex outputName");
            long size = data.readLong();
            byte[] sha256 = new byte[32];
            data.readFully(sha256);
            if (assetName.isEmpty() || size < 0) {
                throw new IOException("Invalid payload DEX entry: " + outputName);
            }
            if (!dexOutputNames.add(outputName)) {
                throw new IOException("Duplicate payload DEX output name: " + outputName);
            }
            entries.add(new DexEntry(assetName, outputName, size, sha256));
        }
        int nativeCount = data.readInt();
        if (nativeCount < 0 || nativeCount > 1000) {
            throw new IOException("Invalid payload native library count: " + nativeCount);
        }
        List<NativeEntry> nativeEntries = new ArrayList<>(nativeCount);
        Set<String> nativeOutputNames = new HashSet<>();
        for (int i = 0; i < nativeCount; i++) {
            String abi = requirePathSegment(data.readUTF(), "native abi");
            String assetName = data.readUTF();
            String outputName = requirePathSegment(data.readUTF(), "native outputName");
            long size = data.readLong();
            byte[] sha256 = new byte[32];
            data.readFully(sha256);
            if (assetName.isEmpty() || size < 0) {
                throw new IOException("Invalid payload native entry: " + outputName);
            }
            if (!nativeOutputNames.add(abi + "/" + outputName)) {
                throw new IOException("Duplicate payload native output name: " + abi + "/" + outputName);
            }
            nativeEntries.add(new NativeEntry(abi, assetName, outputName, size, sha256));
        }
        return new PayloadMetadata(
                id,
                originalApplication,
                originalComponentFactory,
                entries,
                nativeEntries
        );
    }

    /**
     * C-25：id/outputName/abi 会被拼进 {@code File} 路径，只允许单个路径段，
     * 拒绝 {@code ../}、路径分隔符与控制字符，防解包写出 payload 目录。
     * assetName 是 APK 内 zip 条目名（合法含 {@code /}），不在此消毒。
     */
    private static String requirePathSegment(String value, String field) throws IOException {
        if (value.isEmpty() || value.length() > 255
                || value.equals(".") || value.equals("..")) {
            throw new IOException("Invalid payload metadata " + field + ": " + value);
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '/' || c == '\\' || c < 0x20 || c == 0x7f) {
                throw new IOException("Invalid payload metadata " + field + ": " + value);
            }
        }
        return value;
    }

    static final class DexEntry {
        final String assetName;
        final String outputName;
        final long size;
        final byte[] sha256;

        DexEntry(String assetName, String outputName, long size, byte[] sha256) {
            this.assetName = assetName;
            this.outputName = outputName;
            this.size = size;
            this.sha256 = sha256;
        }
    }

    static final class NativeEntry {
        final String abi;
        final String assetName;
        final String outputName;
        final long size;
        final byte[] sha256;

        NativeEntry(String abi, String assetName, String outputName, long size, byte[] sha256) {
            this.abi = abi;
            this.assetName = assetName;
            this.outputName = outputName;
            this.size = size;
            this.sha256 = sha256;
        }
    }
}
