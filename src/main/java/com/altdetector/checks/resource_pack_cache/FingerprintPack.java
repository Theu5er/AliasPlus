package com.altdetector.checks.resource_pack_cache;

import cn.nukkit.resourcepacks.ResourcePack;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 资源包指纹包：固定池里每个包代表一个 bit。
 *
 * <p>检测包（bit=1，filler=false）用完整合法 manifest，能进客户端缓存账本、下次被跳过，
 * 作为"这一位是 1"的凭证；占位包（bit=0，filler=true）用非法 manifest，只在清单里占住
 * 位置、下载后不进缓存账本。两类包 uuid 不同，靠 uuid 隔离——bit=0 的包即便被下载，
 * 缓存的也是占位 uuid，不污染检测位。
 */
public final class FingerprintPack implements ResourcePack {

    private final UUID packId;
    private final String packName;
    private final byte[] data;
    private final byte[] sha256;

    public FingerprintPack(int bit, String packName, boolean filler, byte[] iconData) {
        this(UUID.nameUUIDFromBytes(((filler ? "AliasPackFiller:" : "AliasPackSig:") + bit)
                        .getBytes(StandardCharsets.UTF_8)),
                packName, filler, iconData);
    }

    /** 每次进服随机生成的谎报探测包：uuid 客户端不可能见过，内容是残缺无用包（不进缓存）。 */
    public static FingerprintPack spoofCanary(UUID packId, String packName) {
        return new FingerprintPack(packId, packName, true, null);
    }

    private FingerprintPack(UUID packId, String packName, boolean filler, byte[] iconData) {
        this.packName = (packName == null || packName.isEmpty()) ? "Test" : packName;
        this.packId = packId;
        this.data = filler ? fillerData() : legalManifest(this.packId, this.packName, iconData);
        this.sha256 = sha256(data);
    }

    /** 检测包内容：完整合法 manifest，uuid 必须等于包真实 packId，才能进缓存账本。 */
    private static byte[] legalManifest(UUID packId, String packName, byte[] iconData) {
        String moduleUuid = new UUID(
                packId.getMostSignificantBits() ^ 0xDEADL,
                packId.getLeastSignificantBits() ^ 0xBEEFL
        ).toString();
        String manifest = "{"
                + "\"format_version\":2,"
                + "\"header\":{"
                + "\"name\":\"" + escapeJson(packName) + "\","
                + "\"description\":\"" + escapeJson(packName) + "\","
                + "\"uuid\":\"" + packId + "\","
                + "\"version\":[1,0,0],"
                + "\"min_engine_version\":[1,16,0]"
                + "},"
                + "\"modules\":[{"
                + "\"type\":\"resources\","
                + "\"uuid\":\"" + moduleUuid + "\","
                + "\"version\":[1,0,0]"
                + "}]"
                + "}";
        return buildZip(manifest, iconData);
    }

    /** 占位包内容：非法 manifest，下载但不进缓存账本。 */
    private static byte[] fillerData() {
        return buildZip("{\"a\":1}", null);
    }

    private static String escapeJson(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    public static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static byte[] buildZip(String manifestJson, byte[] iconData) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(manifestJson.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            if (iconData != null && iconData.length > 0) {
                zip.putNextEntry(new ZipEntry("pack_icon.png"));
                zip.write(iconData);
                zip.closeEntry();
            }
        } catch (Exception e) {
            throw new IllegalStateException("build resource pack failed", e);
        }
        return out.toByteArray();
    }

    /** 该包的实际字节内容（Shim 按 uuid 取用）。 */
    public byte[] getData() {
        return data;
    }

    @Override
    public String getPackName() {
        return packName;
    }

    @Override
    public UUID getPackId() {
        return packId;
    }

    @Override
    public String getPackVersion() {
        return "1.0.0";
    }

    @Override
    public int getPackSize() {
        return data.length;
    }

    @Override
    public byte[] getSha256() {
        return sha256.clone();
    }

    @Override
    public byte[] getPackChunk(int off, int len) {
        int readLen = Math.min(len, data.length - off);
        if (readLen <= 0) return new byte[0];
        byte[] chunk = new byte[readLen];
        System.arraycopy(data, off, chunk, 0, readLen);
        return chunk;
    }
}
