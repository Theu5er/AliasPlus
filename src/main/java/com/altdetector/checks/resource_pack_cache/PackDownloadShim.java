package com.altdetector.checks.resource_pack_cache;

import cn.nukkit.Player;
import cn.nukkit.event.EventHandler;
import cn.nukkit.event.EventPriority;
import cn.nukkit.event.Listener;
import cn.nukkit.event.server.DataPacketSendEvent;
import cn.nukkit.network.protocol.DataPacket;
import cn.nukkit.network.protocol.ResourcePackChunkDataPacket;
import cn.nukkit.network.protocol.ResourcePackDataInfoPacket;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 资源包下载替换层。
 *
 * <p>清单阶段已按签名选好检测包 S / 占位包 F，这里只需按 uuid 认出是哪类包、给对应内容，
 * 不改 dataInfo 的 packId（避免客户端 unknown-pack 报错）。
 *
 * <ul>
 *   <li>检测包 S：代表 bit=1，种进缓存、下次被跳过；</li>
 *   <li>占位包 F：清单里占住 bit=0 的位置，下载后不进缓存账本，保持该位为 0。</li>
 * </ul>
 */
public final class PackDownloadShim implements Listener {

    private final Map<UUID, Integer> seedBit = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> fillerBit = new ConcurrentHashMap<>();
    /** 所有需要注册到 ResourcePackManager 的包（S + F）。 */
    private final Map<UUID, FingerprintPack> registered = new ConcurrentHashMap<>();
    /** 纳入管理的玩家（清单被改过）——只对这些连接替换下载数据。 */
    private final Set<UUID> managed = ConcurrentHashMap.newKeySet();

    public PackDownloadShim(int bits, String packName, byte[] iconData) {
        for (int i = 0; i < bits; i++) {
            FingerprintPack s = new FingerprintPack(i, packName, false, iconData);
            FingerprintPack f = new FingerprintPack(i, packName, true, null);
            seedBit.put(s.getPackId(), i);
            fillerBit.put(f.getPackId(), i);
            registered.put(s.getPackId(), s);
            registered.put(f.getPackId(), f);
        }
    }

    /** 注册/取用包对象（Detector 注册到 manager 时用）。 */
    public FingerprintPack pack(UUID id) {
        return registered.get(id);
    }

    public Collection<FingerprintPack> allPacks() {
        return registered.values();
    }

    public UUID seedId(int bit) {
        for (Map.Entry<UUID, Integer> e : seedBit.entrySet())
            if (e.getValue() == bit) return e.getKey();
        return null;
    }

    public UUID fillerId(int bit) {
        for (Map.Entry<UUID, Integer> e : fillerBit.entrySet())
            if (e.getValue() == bit) return e.getKey();
        return null;
    }

    /** uuid 是检测包 S 吗；是则返回 bit，否则 -1。 */
    public int seedIndexOf(UUID id) {
        Integer b = seedBit.get(id);
        return b == null ? -1 : b;
    }

    /** uuid 是占位包 F 吗；是则返回 bit，否则 -1。 */
    public int fillerIndexOf(UUID id) {
        Integer b = fillerBit.get(id);
        return b == null ? -1 : b;
    }

    /** 标记/取消玩家纳入管理。 */
    public void manage(Player player) {
        managed.add(player.getUniqueId());
    }

    public void unmanage(Player player) {
        managed.remove(player.getUniqueId());
    }

    @EventHandler(priority = EventPriority.LOW)
    public void onPacketSend(DataPacketSendEvent event) {
        Player player = event.getPlayer();
        if (player == null) return;
        UUID pid = player.getUniqueId();
        if (pid == null || !managed.contains(pid)) return;
        DataPacket packet = event.getPacket();

        if (packet instanceof ResourcePackDataInfoPacket) {
            ResourcePackDataInfoPacket info = (ResourcePackDataInfoPacket) packet;
            byte[] payload = payloadFor(info.packId);
            if (payload == null) return; // 服务器自己的资源包，原样下发
            apply(info, payload);
        } else if (packet instanceof ResourcePackChunkDataPacket) {
            ResourcePackChunkDataPacket chunk = (ResourcePackChunkDataPacket) packet;
            byte[] payload = payloadFor(chunk.packId);
            if (payload == null) return;
            slice(chunk, payload);
        }
    }

    /** 按 uuid 返回该类包的内容；非指纹包返回 null。 */
    private byte[] payloadFor(UUID id) {
        FingerprintPack p = registered.get(id);
        return p == null ? null : p.getData();
    }

    /** 改写 dataInfo 的大小/哈希/分片数；保留 type，UI 不显示靠非法 manifest。 */
    private void apply(ResourcePackDataInfoPacket info, byte[] payload) {
        info.sha256 = FingerprintPack.sha256(payload);
        info.compressedPackSize = payload.length;
        int maxChunk = info.maxChunkSize > 0 ? info.maxChunkSize : payload.length;
        info.chunkCount = Math.max(1, (int) Math.ceil(payload.length / (double) maxChunk));
    }

    private void slice(ResourcePackChunkDataPacket chunk, byte[] payload) {
        int offset = (int) chunk.progress;
        if (offset < 0 || offset >= payload.length) {
            chunk.data = new byte[0];
            return;
        }
        int max = chunk.data.length > 0 ? chunk.data.length : payload.length - offset;
        int len = Math.min(max, payload.length - offset);
        byte[] out = new byte[len];
        System.arraycopy(payload, offset, out, 0, len);
        chunk.data = out;
    }
}
