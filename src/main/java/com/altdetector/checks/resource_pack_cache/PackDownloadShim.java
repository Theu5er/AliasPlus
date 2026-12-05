package com.altdetector.checks.resource_pack_cache;

import cn.nukkit.Player;
import cn.nukkit.event.EventHandler;
import cn.nukkit.event.EventPriority;
import cn.nukkit.event.Listener;
import cn.nukkit.event.server.DataPacketSendEvent;
import cn.nukkit.network.protocol.DataPacket;
import cn.nukkit.network.protocol.ResourcePackChunkDataPacket;
import cn.nukkit.network.protocol.ResourcePackDataInfoPacket;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 资源包清单照常列出候选包，下载数据按包区分：玩家自己的包给真实内容，其余指纹包给一份结构不完整的包。
 *
 * <p>客户端按清单请求别人的包时拿不到可用的资源包内容，但 uuid 仍是它请求的那个，
 * 所以缓存记录照常建立，检测不受影响。dataInfo 里的 sha256、大小、分片数同步改写，
 * 保证客户端校验通过、下载流程能走完。
 *
 * <p>这一层只做数据替换，不碰清单、不碰判定。
 */
public class PackDownloadShim implements Listener {

    private final Map<UUID, byte[]> ownData = new ConcurrentHashMap<>();
    private final Map<UUID, byte[]> ownHash = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> ownPackId = new ConcurrentHashMap<>();
    private final Set<UUID> fingerprintIds = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Integer> maxChunks = new ConcurrentHashMap<>();

    /** 结构不完整的包：合法 zip、有 manifest.json，但缺少 header 与 modules。 */
    private static final byte[] INVALID_ZIP = buildInvalidZip();

    private static byte[] buildInvalidZip() {
        byte[] manifest = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(manifest);
            zip.closeEntry();
        } catch (IOException e) {
            throw new IllegalStateException("build invalid zip failed", e);
        }
        return out.toByteArray();
    }

    /** 登记指纹包 uuid，只有这些包的下载会被替换。 */
    public void markFingerprint(UUID packId) {
        if (packId != null) fingerprintIds.add(packId);
    }

    /** 记录玩家自己的包，登录分发阶段调用。 */
    public void remember(Player player, FingerprintPack pack) {
        if (player == null || pack == null) return;
        UUID id = player.getUniqueId();
        if (id == null) return;
        byte[] data = pack.getPackChunk(0, pack.getPackSize());
        ownData.put(id, data);
        ownPackId.put(id, pack.getPackId());
        ownHash.put(id, sha256(data));
    }

    /** 玩家下线时清掉，避免残留。 */
    public void forget(Player player) {
        if (player == null) return;
        UUID id = player.getUniqueId();
        if (id == null) return;
        ownData.remove(id);
        ownHash.remove(id);
        ownPackId.remove(id);
    }

    @EventHandler(priority = EventPriority.LOW)
    public void onPacketSend(DataPacketSendEvent event) {
        Player player = event.getPlayer();
        if (player == null) return;
        UUID id = player.getUniqueId();
        if (id == null) return;          // 登录完成前 uuid 为空，不能拿来做 map 键
        byte[] data = ownData.get(id);
        if (data == null) return;

        UUID myPackId = ownPackId.get(id);
        DataPacket packet = event.getPacket();
        if (packet instanceof ResourcePackDataInfoPacket) {
            ResourcePackDataInfoPacket info = (ResourcePackDataInfoPacket) packet;
            if (!fingerprintIds.contains(info.packId)) return;   // 服务器自己的资源包原样下发
            // 试验：只有自己那一个包给真实数据，其余指纹包给结构不合法的 manifest
            boolean mine = info.packId.equals(myPackId);
            byte[] payload = mine ? data : INVALID_ZIP;
            byte[] hash = mine ? ownHash.get(id) : sha256(INVALID_ZIP);
            if (hash != null) info.sha256 = hash;
            info.compressedPackSize = payload.length;
            int maxChunk = info.maxChunkSize > 0 ? info.maxChunkSize : payload.length;
            // 存兜底后的值：下面切分片时若拿到 0，会切出空包让客户端一直重试
            maxChunks.put(info.packId, maxChunk);
            info.chunkCount = Math.max(1, (int) Math.ceil(payload.length / (double) maxChunk));
        } else if (packet instanceof ResourcePackChunkDataPacket) {
            ResourcePackChunkDataPacket chunk = (ResourcePackChunkDataPacket) packet;
            if (!fingerprintIds.contains(chunk.packId)) return;  // 同上
            byte[] payload = chunk.packId.equals(myPackId) ? data : INVALID_ZIP;
            int offset = (int) chunk.progress;
            if (offset < 0 || offset >= payload.length) return;
            // 分片长度必须按我们自己声明的 size 算，不能沿用原包的分片长度
            int max = maxChunks.getOrDefault(chunk.packId, payload.length);
            if (max <= 0) max = payload.length;
            int len = Math.min(max, payload.length - offset);
            byte[] out = new byte[len];
            System.arraycopy(payload, offset, out, 0, len);
            chunk.data = out;
        }
    }

    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 failed", e);
        }
    }
}
