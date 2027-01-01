package com.altdetector.checks;

import com.altdetector.punish.PunishManager;

import cn.nukkit.Player;
import cn.nukkit.event.EventHandler;
import cn.nukkit.event.Listener;
import cn.nukkit.event.player.PlayerJoinEvent;
import cn.nukkit.event.player.PlayerQuitEvent;
import cn.nukkit.event.server.DataPacketReceiveEvent;
import cn.nukkit.level.Level;
import cn.nukkit.level.util.BitArrayVersion;
import cn.nukkit.level.util.PalettedBlockStorage;
import cn.nukkit.math.BlockVector3;
import cn.nukkit.network.protocol.ClientCacheBlobStatusPacket;
import cn.nukkit.network.protocol.ClientCacheMissResponsePacket;
import cn.nukkit.network.protocol.ClientCacheStatusPacket;
import cn.nukkit.network.protocol.DataPacket;
import cn.nukkit.network.protocol.LevelChunkPacket;
import cn.nukkit.network.protocol.ProtocolInfo;
import cn.nukkit.network.protocol.SubChunkPacket;
import cn.nukkit.network.protocol.SubChunkRequestPacket;
import cn.nukkit.network.protocol.types.SubChunkRequestResult;
import cn.nukkit.scheduler.TaskHandler;
import com.altdetector.AltDetector;
import com.altdetector.util.Uuids;
import com.altdetector.store.PlayerStore;
import com.altdetector.util.XxHash64;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Client Blob Cache 维度检测。
 *
 * <p>基岩客户端内置持久 blob 缓存（内容寻址、跨账号共享）：为每个账号生成唯一 biome
 * 指纹 blob；玩家进服后自动发起探测（cacheEnabled 区块：4 个共享负段 blob 作结构承载，
 * 其余 subchunk 槽与 biome 槽合并携带多个指纹 blob，单区块最多 21 个），客户端 0x87
 * 响应中 hit 的指纹即代表该设备缓存过对应账号——换号命中即关联。
 *
 * <p>共享负段 blob 同时是探测区块的结构承载（客户端只处理含已知负段的 cacheEnabled 区块），
 * 其 hit 仅说明设备玩过本服，与小号判断无关，静默跳过。
 */
public class BlobDetector implements Listener {

    private static final int MIN_BLOB_PROTOCOL = ProtocolInfo.v1_18_0;
    /** 1.18.30 起主世界 biome 改为 3D 分段；此前是 2D 256 列，只占 1 个 blob。 */
    private static final int PROTOCOL_3D_BIOMES = ProtocolInfo.v1_18_30;
    /** 1.19.80 起负段 subchunk 从 V8({8,0}) 改为 V9({9,0,-4+i})。 */
    private static final int PROTOCOL_NEG_SUBCHUNK_V9 = ProtocolInfo.v1_19_80;
    private static final int OVERWORLD_BIOME_SECTIONS = 24;
    private static final int LEGACY_BIOME_COLUMNS = 256;
    /** 1.18.0–1.18.29：核心 serialize1_18_0 固定按 25 段写 biome，2D 时同一份 palette 重复 25 次。 */
    private static final int LEGACY_BIOME_SECTIONS = 25;
    private static final int NEGATIVE_SUB_CHUNKS = 4;

    /** V8 负段：4 个槽内容相同，核心 negativeSubChunkBlobsV8 均为 {8,0}。 */
    private static final byte[] NEG_BLOB_V8 = new byte[]{(byte) 8, (byte) 0};
    private static final long[] NEG_BLOB_HASHES_V8 = new long[NEGATIVE_SUB_CHUNKS];
    private static final byte[][] NEG_BLOBS_V9 = new byte[NEGATIVE_SUB_CHUNKS][];
    private static final long[] NEG_BLOB_HASHES_V9 = new long[NEGATIVE_SUB_CHUNKS];

    static {
        long v8Hash = XxHash64.hash(NEG_BLOB_V8, 0L);
        for (int i = 0; i < NEGATIVE_SUB_CHUNKS; i++) {
            NEG_BLOB_HASHES_V8[i] = v8Hash;
            NEG_BLOBS_V9[i] = new byte[]{(byte) 9, (byte) 0, (byte) (-4 + i)};
            NEG_BLOB_HASHES_V9[i] = XxHash64.hash(NEG_BLOBS_V9[i], 0L);
        }
    }

    private static boolean useV9Negative(int protocol) {
        return protocol >= PROTOCOL_NEG_SUBCHUNK_V9;
    }

    private static long[] negBlobHashes(int protocol) {
        return useV9Negative(protocol) ? NEG_BLOB_HASHES_V9 : NEG_BLOB_HASHES_V8;
    }

    private static byte[] negBlob(int protocol, int index) {
        return useV9Negative(protocol) ? NEG_BLOBS_V9[index] : NEG_BLOB_V8;
    }

    private static final int[] BIOME_POOL = {1, 2, 3, 4, 5};
    private static final int PROBE_CHUNK_BASE = 200_000;

    /**
     * 每个探测区块的 subchunk 槽数（主世界满额 24：4 个负段 + 20 个指纹）。
     * blobIds 数组 = subChunkCount 个 subchunk blob + 1 个 biome blob，
     * 因此单个区块最多可探测 {@link #FPS_PER_CHUNK} = 21 个指纹。
     */
    private static final int PROBE_SUBCHUNK_SLOTS = 24;
    private static final int FPS_PER_CHUNK = PROBE_SUBCHUNK_SLOTS - NEGATIVE_SUB_CHUNKS + 1;

    private final AltDetector plugin;
    private final PlayerStore store;

    private Map<String, String> blobIds = new ConcurrentHashMap<>();
    /** 当前探测池内每个指纹的时间戳；过期时只移除探测资格。 */
    private Map<String, Long> blobTs = new ConcurrentHashMap<>();
    private Map<String, List<String>> blobClaims = new LinkedHashMap<>();
    /** blob hash → 指纹内容（按 hash 缓存，避免同账号跨协议数据互相覆盖）。 */
    private final Map<Long, byte[]> blobData = new ConcurrentHashMap<>();
    /** blobId → 指纹主人的 uuid。 */
    private final Map<Long, String> blobOwners = new ConcurrentHashMap<>();
    private final Map<UUID, Set<Long>> pendingProbe = new ConcurrentHashMap<>();
    private final Map<UUID, Set<Long>> pendingChunks = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> cacheSupported = new ConcurrentHashMap<>();
    private final Map<Player, Boolean> preLoginSupported = java.util.Collections.synchronizedMap(new WeakHashMap<>());
    private final Set<UUID> cacheStatusSent = ConcurrentHashMap.newKeySet();
    private final Set<UUID> fullScanPending = ConcurrentHashMap.newKeySet();
    private final Map<UUID, TaskHandler> scanTimeouts = new ConcurrentHashMap<>();
    /** 扫描中命中已惩罚账号指纹的账号：按扫描玩家 uuid 隔离，各自扫描结束（finishScan）后只结算自己的待封。 */
    private final Map<UUID, Set<String>> autoPunishPending = new ConcurrentHashMap<>();

    public BlobDetector(AltDetector plugin, PlayerStore store) {
        this.plugin = plugin;
        this.store = store;
    }

    /** BlobCache 排查日志。仅当 config 里 debug.blobcache=true 时输出。 */
    private void debug(String message) {
        if (plugin.blobDebugEnabled()) plugin.getLogger().info("[blob-debug] " + message);
    }

    /* ================================================================== */
    /*  生命周期                                                          */
    /* ================================================================== */

    public void loadData() {
        this.blobIds = new ConcurrentHashMap<>();
        this.blobTs = new ConcurrentHashMap<>();
        this.blobClaims = new LinkedHashMap<>();
        long ttl = this.plugin.getBlobExpireMs();
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Map<String, Object>> pe : store.getPlayers().entrySet()) {
            String uuid = pe.getKey();
            Object blobRaw = pe.getValue().get("blob");
            if (!(blobRaw instanceof Map)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> blob = (Map<String, Object>) blobRaw;
            if (blob == null) continue;
            Object idObj = blob.get("id");
            if (idObj != null && !String.valueOf(idObj).isEmpty() && !"null".equalsIgnoreCase(String.valueOf(idObj))) {
                // 过期只让指纹退出探测池，不跳过下面的 claimed_by：已形成的关联仍要能被 /alias 查到
                if (isFreshTs(blob.get("ts"), ttl, now)) {
                    this.blobIds.put(uuid, String.valueOf(idObj));
                    Object tsRaw = blob.get("ts");
                    this.blobTs.put(uuid, tsRaw instanceof Number ? ((Number) tsRaw).longValue() : 0L);
                }
            }
            Object cb = blob.get("claimed_by");
            if (cb instanceof List) {
                List<String> list = new ArrayList<>();
                for (Object o : (List<Object>) cb) list.add(String.valueOf(o));
                if (!list.isEmpty()) this.blobClaims.put(uuid, list);
            }
        }

        this.blobData.clear();
        this.blobOwners.clear();
        for (Map.Entry<String, String> e : this.blobIds.entrySet()) {
            try {
                long id = Long.parseUnsignedLong(e.getValue(), 16);
                this.blobOwners.put(id, Uuids.normalize(e.getKey()));
            } catch (Exception ignored) {
            }
        }
    }

    /** 直接用查询结果里的时间戳判断新鲜度，省掉每个玩家一次单独查询。 */
    private static boolean isFreshTs(Object tsRaw, long ttlMs, long now) {
        if (ttlMs <= 0) return true;
        if (!(tsRaw instanceof Number)) return false;
        long ts = ((Number) tsRaw).longValue();
        return ts > 0 && now - ts <= ttlMs;
    }

    /** 仅从内存探测池移除过期指纹，不删除数据库中的 blob_claims 关联。 */
    private void pruneExpiredBlobs() {
        long ttl = this.plugin.getBlobExpireMs();
        if (ttl <= 0 || this.blobTs.isEmpty()) return;
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Long> entry : new ArrayList<>(this.blobTs.entrySet())) {
            if (isFreshTs(entry.getValue(), ttl, now)) continue;
            String owner = entry.getKey();
            this.blobTs.remove(owner);
            String hex = this.blobIds.remove(owner);
            if (hex != null) {
                Long id = parseBlobId(hex);
                if (id != null) this.blobOwners.remove(id, Uuids.normalize(owner));
            }
        }
    }

    /** 玩家登录时刷新内存时间戳，与数据库的节流写盘分开处理。 */
    public void touchBlob(String playerUuid) {
        String key = Uuids.normalize(playerUuid);
        if (key.isEmpty()) return;
        this.store.touchBlob(key);
        if (this.blobIds.containsKey(key)) {
            this.blobTs.put(key, System.currentTimeMillis());
        }
    }

    /* ================================================================== */
    /*  事件                                                              */
    /* ================================================================== */

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        if (!plugin.blobEnabled()) return;
        Player player = event.getPlayer();
        this.debug("join " + player.getName() + " 开始 BlobCache 检测");
        Boolean early = this.preLoginSupported.remove(player);
        if (early != null) {
            this.cacheSupported.put(player.getUniqueId(), early);
        }
        this.pruneExpiredBlobs();
        // 确保该账号的指纹记录存在
        try {
            this.ensureBlob(Uuids.keyOf(player), player.protocol);
        } catch (Exception ignored) {
        }

        // 进服立即探测。scanPlayer 内部会自行校验 spawned、cache 支持与所在维度，
        // 条件未就绪时自动重试，条件不满足时静默结束。
        this.startFullScan(player);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        this.debug("quit " + event.getPlayer().getName());
        pendingProbe.remove(uuid);
        pendingChunks.remove(uuid);
        cacheSupported.remove(uuid);
        cacheStatusSent.remove(uuid);
        // 走 finishScan 正规收尾：清 fullScanPending、取消超时任务、结算自动惩罚
        this.finishScan(uuid);
    }

    @EventHandler
    public void onBlobCacheReceive(DataPacketReceiveEvent event) {
        Player player = event.getPlayer();
        if (player == null) return;
        DataPacket packet = event.getPacket();

        if (packet instanceof ClientCacheStatusPacket) {
            boolean supported = ((ClientCacheStatusPacket) packet).supported;
            this.debug("收到缓存状态包 " + player.getName() + " supported=" + supported);
            if (player.loggedIn || player.spawned) {
                this.cacheSupported.put(player.getUniqueId(), supported);
            } else {
                this.preLoginSupported.put(player, supported);
            }
            return;
        }

        if (packet instanceof ClientCacheBlobStatusPacket) {
            // 不取消事件：让核心的 ClientCacheBlobStatusProcessor 照常处理区块缓存，
            // Alias+ 只旁听 hit/miss 做指纹关联
            this.handleBlobStatus(player, (ClientCacheBlobStatusPacket) packet);
            return;
        }

        if (packet instanceof SubChunkRequestPacket) {
            SubChunkRequestPacket req = (SubChunkRequestPacket) packet;
            Set<Long> chunks = this.pendingChunks.get(player.getUniqueId());
            if (chunks != null && !chunks.isEmpty()) {
                long key = chunkKey(req.subChunkPosition.x, req.subChunkPosition.z);
                if (chunks.contains(key)) {
                    event.setCancelled();
                    this.sendAirSubChunks(player, req);
                }
            }
        }
    }

    /* ================================================================== */
    /*  完整扫描（/alias 对在线玩家触发）                                    */
    /* ================================================================== */

    /** 发起完整 BlobCache 扫描（探测全部已知指纹，含其自身）。进服自动触发。静默执行。 */
    public void startFullScan(Player player) {
        UUID uuid = player.getUniqueId();
        if (!this.fullScanPending.add(uuid)) return;
        this.scanPlayer(player, 0);
    }

    private void scanPlayer(Player player, int attempt) {
        UUID uuid = player.getUniqueId();

        if (!player.isConnected()) {
            this.debug("scan " + player.getName() + " 已断开，终止");
            this.finishScan(uuid);
            return;
        }
        if (!player.spawned && attempt < 10) {
            // join 事件可能早于 spawn 完成：等待后重试
            plugin.getServer().getScheduler().scheduleDelayedTask(plugin, () -> {
                if (player.isConnected()) this.scanPlayer(player, attempt + 1);
                else this.finishScan(uuid);
            }, 20);
            return;
        }
        if (!player.spawned || player.protocol < MIN_BLOB_PROTOCOL) {
            this.debug("scan " + player.getName() + " 未生成或协议过低 protocol=" + player.protocol + "，跳过");
            this.finishScan(uuid);
            return;
        }

        Boolean supported = this.cacheSupported.get(uuid);
        if (supported == null) {
            this.debug("scan " + player.getName() + " 等待缓存状态包 attempt=" + attempt);
            if (attempt < 10) {
                plugin.getServer().getScheduler().scheduleDelayedTask(plugin, () -> {
                    if (player.isConnected() && player.spawned) this.scanPlayer(player, attempt + 1);
                    else this.finishScan(uuid);
                }, 20);
            } else {
                this.finishScan(uuid);
            }
            return;
        }
        if (!supported) {
            this.debug("scan " + player.getName() + " 客户端不支持缓存，跳过");
            this.finishScan(uuid);
            return;
        }
        if (player.getLevel() == null || player.getLevel().getDimension() != Level.DIMENSION_OVERWORLD) {
            this.debug("scan " + player.getName() + " 不在主世界，跳过");
            this.finishScan(uuid);
            return;
        }

        String identityKey = Uuids.keyOf(player);
        this.pruneExpiredBlobs();
        long ownId = this.ensureBlob(identityKey, player.protocol);

        // 完整扫描：引用全部已知指纹（含其自身——自身 miss 会被下发打标，
        // 使该设备缓存住此账号的指纹，供之后同设备其他账号命中）
        List<Long> ids = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        ids.add(ownId);
        seen.add(ownId);
        for (String other : this.blobIds.keySet()) {
            if (other.equals(identityKey)) continue;
            Long id = this.parseBlobId(this.blobIds.get(other));
            if (id != null && seen.add(id)) ids.add(id);
        }
        this.debug("scan " + player.getName() + " 探测指纹数=" + ids.size() + " ownId=" + Long.toHexString(ownId));

        if (this.cacheStatusSent.add(uuid)) {
            ClientCacheStatusPacket enable = new ClientCacheStatusPacket();
            enable.supported = true;
            player.dataPacket(enable);
        }

        // 兜底超时：客户端 0x87 丢失时不至于永远挂起；部分结果同样保存
        TaskHandler timeout = plugin.getServer().getScheduler().scheduleDelayedTask(plugin, () -> {
            if (this.fullScanPending.contains(uuid)) {
                this.pendingProbe.remove(uuid);
                this.pendingChunks.remove(uuid);
                this.finishScan(uuid);
            }
        }, 600);
        TaskHandler old = this.scanTimeouts.put(uuid, timeout);
        if (old != null) old.cancel();

        plugin.getServer().getScheduler().scheduleDelayedTask(plugin, () -> {
            if (player.isConnected() && player.spawned) {
                try {
                    this.sendProbeChunks(player, ids);
                } catch (Exception e) {
                    plugin.getLogger().warning("Failed to send blob probe chunk: " + e);
                    this.finishScan(uuid);
                }
            } else {
                this.finishScan(uuid);
            }
        }, 5);
    }

    private void finishScan(UUID uuid) {
        if (!this.fullScanPending.remove(uuid)) return;
        TaskHandler timeout = this.scanTimeouts.remove(uuid);
        if (timeout != null) timeout.cancel();
        // 只结算本玩家自己的待惩罚，不动其他玩家挂起中的条目：
        // 别人的 finishScan 提前 clear 全局集合会让本玩家后发现的 claim 来不及落盘，
        // punish 收集关联账号时漏掉本轮命中。按 uuid 隔离后各扫各的、互不干扰。
        Set<String> mine = this.autoPunishPending.remove(uuid);
        if (mine == null || mine.isEmpty()) return;
        this.debug("finishScan uuid=" + uuid + " 结算本玩家待惩罚账号=" + mine.size());

        // 检测结束：此时本玩家本轮 claim 已全部落盘，
        // punish 收集关联账号时不会漏掉本轮扫描发现的命中
        for (String claimer : mine) plugin.punish(claimer, PunishManager.SOURCE_BLOB_CACHE);
    }

    /* ================================================================== */
    /*  探测与响应                                                         */
    /* ================================================================== */

    private void sendProbeChunks(Player player, List<Long> ids) {
        UUID uuid = player.getUniqueId();
        int base = Math.abs(uuid.hashCode());
        int bx = PROBE_CHUNK_BASE + (base & 0xFFFF);
        int bz = PROBE_CHUNK_BASE + ((base >>> 16) & 0xFFFF);
        this.debug("probe " + player.getName() + " 指纹数=" + ids.size() + " 区块基址=(" + bx + "," + bz + ")");

        long[] negHashes = negBlobHashes(player.protocol);
        Set<Long> pending = ConcurrentHashMap.newKeySet();
        Set<Long> chunks = ConcurrentHashMap.newKeySet();
        for (long h : negHashes) pending.add(h);

        // 合并探测：一个 cacheEnabled 区块可引用多个 blob（blobIds = subChunkCount 个
        // subchunk blob + 1 个 biome blob）。前 4 个 subchunk 槽固定放共享负段 blob
        // （客户端只处理含已知负段的区块），其余 subchunk 槽与 biome 槽依次放指纹，
        // 单区块最多探测 FPS_PER_CHUNK 个指纹，N 个指纹只需 ceil(N / FPS_PER_CHUNK) 个包。
        int chunkIndex = 0;
        for (int i = 0; i < ids.size(); i += FPS_PER_CHUNK) {
            List<Long> batch = ids.subList(i, Math.min(ids.size(), i + FPS_PER_CHUNK));
            int cx = bx + chunkIndex;
            int cz = bz;
            chunkIndex++;
            try {
                int fpsInSubchunks = Math.max(0, batch.size() - 1);
                LevelChunkPacket pk = new LevelChunkPacket();
                pk.chunkX = cx;
                pk.chunkZ = cz;
                pk.dimension = Level.DIMENSION_OVERWORLD;
                pk.subChunkCount = NEGATIVE_SUB_CHUNKS + fpsInSubchunks;
                pk.cacheEnabled = true;
                long[] blobIds = new long[pk.subChunkCount + 1];
                System.arraycopy(negHashes, 0, blobIds, 0, NEGATIVE_SUB_CHUNKS);
                for (int j = 0; j < fpsInSubchunks; j++)
                    blobIds[NEGATIVE_SUB_CHUNKS + j] = batch.get(j);
                blobIds[blobIds.length - 1] = batch.get(batch.size() - 1); // biome 槽
                pk.blobIds = blobIds;
                pk.data = new byte[]{0};
                player.dataPacket(pk);
                this.debug("  发送探测包 cx=" + cx + " cz=" + cz + " 含指纹 " + batch.size() + " 个");
                for (long fp : batch) pending.add(fp);
                chunks.add(chunkKey(cx, cz));
            } catch (Exception e) {
                plugin.getLogger().warning("Failed to send blob probe chunk: " + e);
            }
        }

        this.pendingProbe.put(uuid, pending);
        this.pendingChunks.put(uuid, chunks);
    }

    private void handleBlobStatus(Player player, ClientCacheBlobStatusPacket status) {
        UUID uuid = player.getUniqueId();
        String identityKey = Uuids.keyOf(player);
        Set<Long> pending = this.pendingProbe.get(uuid);
        if (pending == null || pending.isEmpty()) return;
        this.debug("收到 blob 响应 " + player.getName() + " miss=" + status.missHashes.length + " hit=" + status.hitHashes.length + " 待确认=" + pending.size());

        List<Long> missHashes = new ArrayList<>();
        List<byte[]> missPayloads = new ArrayList<>();
        for (long id : status.missHashes) {
            if (!pending.contains(id)) continue;
            String owner = this.blobOwners.get(id);
            if (owner != null && !owner.equals(identityKey)) {
                continue;
            }
            byte[] data = this.getBlobData(id, player.protocol);
            if (data == null) continue;
            missHashes.add(id);
            missPayloads.add(data);
        }
        if (!missHashes.isEmpty()) {
            ClientCacheMissResponsePacket missResponse = new ClientCacheMissResponsePacket();
            missResponse.hashes = new long[missHashes.size()];
            missResponse.payloads = new byte[missPayloads.size()][];
            for (int i = 0; i < missHashes.size(); i++) {
                missResponse.hashes[i] = missHashes.get(i);
                missResponse.payloads[i] = missPayloads.get(i);
            }
            player.dataPacket(missResponse);
        }

        for (long id : status.hitHashes) {
            if (!pending.contains(id)) continue;
            String owner = this.blobOwners.get(id);
            if (owner == null) continue; // 共享负段 hit：仅说明设备玩过本服，与小号判断无关，静默跳过
            if (owner.equals(identityKey)) continue;
            this.debug("  命中指纹 owner=" + owner + " → 连坐 " + identityKey);
            this.addBlobClaim(owner, identityKey, player);
        }

        pending.removeAll(this.toSet(status.missHashes));
        pending.removeAll(this.toSet(status.hitHashes));
        if (pending.isEmpty()) {
            this.pendingProbe.remove(uuid);
            this.pendingChunks.remove(uuid);
            this.finishScan(uuid);
        }
    }

    private void sendAirSubChunks(Player player, SubChunkRequestPacket req) {
        try {
            SubChunkPacket resp = new SubChunkPacket();
            resp.dimension = req.dimension;
            resp.cacheEnabled = false;
            resp.centerPosition = req.subChunkPosition;
            if (req.positionOffsets.isEmpty()) {
                SubChunkPacket.SubChunkData d = new SubChunkPacket.SubChunkData();
                d.position = req.subChunkPosition;
                d.offset = new BlockVector3(0, 0, 0);
                d.result = SubChunkRequestResult.SUCCESS_ALL_AIR;
                d.data = new byte[0];
                resp.subChunks.add(d);
            } else {
                for (BlockVector3 off : req.positionOffsets) {
                    SubChunkPacket.SubChunkData d = new SubChunkPacket.SubChunkData();
                    d.position = req.subChunkPosition.add(off.x, off.y, off.z);
                    d.offset = off;
                    d.result = SubChunkRequestResult.SUCCESS_ALL_AIR;
                    d.data = new byte[0];
                    resp.subChunks.add(d);
                }
            }
            player.dataPacket(resp);
        } catch (Exception e) {
            plugin.getLogger().warning("Failed to respond to subchunk probe request: " + e);
        }
    }

    /* ================================================================== */
    /*  指纹 blob 生成与管理                                                */
    /* ================================================================== */

    /** 确保该账号的指纹 blob 存在并返回 id；指纹内容由身份键确定性派生。 */
    private long ensureBlob(String ownerKey, int protocol) {
        String key = Uuids.normalize(ownerKey);
        String hex = this.blobIds.get(key);
        Long id = hex != null ? this.parseBlobId(hex) : null;
        if (id != null) {
            this.debug("ensureBlob " + key + " 复用已有指纹 " + Long.toHexString(id));
            return id;
        }
        UUID identity = Uuids.blobIdentity(key);
        byte[] data = this.buildBiomeBlob(identity, protocol);
        long newId = XxHash64.hash(data, 0L);
        this.blobIds.put(key, toHex(newId));
        this.blobTs.put(key, System.currentTimeMillis());
        this.blobData.put(newId, data);
        this.blobOwners.put(newId, key);
        this.store.saveBlobId(key, toHex(newId));
        this.debug("ensureBlob " + key + " 新生成指纹 " + Long.toHexString(newId));
        return newId;
    }

    private byte[] getBlobData(long blobId, int protocol) {
        long[] negHashes = negBlobHashes(protocol);
        for (int i = 0; i < NEGATIVE_SUB_CHUNKS; i++) {
            if (negHashes[i] == blobId) return negBlob(protocol, i);
        }
        byte[] cached = this.blobData.get(blobId);
        if (cached != null) return cached;
        String ownerKey = this.blobOwners.get(blobId);
        if (ownerKey == null) return null;
        UUID identity = Uuids.blobIdentity(ownerKey);
        byte[] data = this.buildBiomeBlob(identity, protocol);
        // 跨协议混服：库里指纹可能是另一 biome 格式生成的，按当前协议重建会对不上 hash；
        // 此时回退另一种格式，保证下发内容与内容寻址 hash 一致
        if (XxHash64.hash(data, 0L) != blobId) {
            byte[] alt = this.buildBiomeBlob(identity,
                    protocol < PROTOCOL_3D_BIOMES ? PROTOCOL_3D_BIOMES : MIN_BLOB_PROTOCOL);
            if (XxHash64.hash(alt, 0L) != blobId) return null; // 两种格式都对不上，宁可不下发也不发错内容
            data = alt;
        }
        this.blobData.put(blobId, data);
        return data;
    }

    private byte[] buildBiomeBlob(UUID uuid, int protocol) {
        cn.nukkit.utils.BinaryStream stream = new cn.nukkit.utils.BinaryStream();
        Random rng = new Random(uuid.getMostSignificantBits() ^ uuid.getLeastSignificantBits());
        if (protocol < PROTOCOL_3D_BIOMES) {
            // 1.18.0–1.18.29：2D biome（256 列）打包成 1 份 palette，核心固定重复 25 段
            byte[] columns = new byte[LEGACY_BIOME_COLUMNS];
            for (int i = 0; i < columns.length; i++) {
                columns[i] = (byte) BIOME_POOL[rng.nextInt(BIOME_POOL.length)];
            }
            PalettedBlockStorage.fromBiomeColumns(columns).writeTo(stream);
            byte[] one = stream.getBuffer();
            byte[] out = new byte[one.length * LEGACY_BIOME_SECTIONS];
            for (int i = 0; i < LEGACY_BIOME_SECTIONS; i++) {
                System.arraycopy(one, 0, out, one.length * i, one.length);
            }
            return out;
        }
        for (int i = 0; i < OVERWORLD_BIOME_SECTIONS; i++) {
            PalettedBlockStorage storage = PalettedBlockStorage.createWithDefaultState(
                    BitArrayVersion.V0, BIOME_POOL[rng.nextInt(BIOME_POOL.length)]);
            storage.writeTo(stream, id -> id);
        }
        return stream.getBuffer();
    }

    private void addBlobClaim(String ownerKey, String claimerKey, Player claimerPlayer) {
        List<String> list = this.blobClaims.computeIfAbsent(ownerKey, k -> new ArrayList<>());
        if (!list.contains(claimerKey)) {
            list.add(claimerKey);
            this.store.addBlobClaim(ownerKey, claimerKey);
            this.debug("claim 记录 owner=" + ownerKey + " claimer=" + claimerKey);
        } else {
            this.debug("claim 重复 owner=" + ownerKey + " claimer=" + claimerKey + " 已存在");
        }
        // 命中已惩罚账号的指纹（同设备）：先登记，扫描结束（finishScan）后统一惩罚，
        // 确保惩罚时本次检测的全部 claim 已落盘
        // owner 被封过、且 claimer 自己还没被封，才需要补一次；
        // 已封禁的 claimer 反复进服会重复排队，日志里刷一堆重复惩罚
        if (plugin.isPunished(ownerKey) && !plugin.isPunished(claimerKey)) {
            this.debug("owner " + ownerKey + " 已封禁，登记待惩罚 " + claimerKey);
            // 按当前扫描玩家的 uuid 归档，finishScan 只结算自己这一份
            this.autoPunishPending.computeIfAbsent(claimerPlayer.getUniqueId(), k -> ConcurrentHashMap.newKeySet())
                    .add(claimerKey);
        }
    }

    /**
     * /alias 输出用：与目标玩家在 Blob 维度关联的账号——<b>单向判定</b>（谁命中了它的指纹），
     * 与资源包缓存一致。只展示"哪些账号的设备缓存过目标账号的指纹 blob"——0x87 的 hitHashes
     * 由客户端说了算，双向展示会让冒充者得以把受害者挂到自己名下（punish 连坐定向误封）。
     */
    public Set<String> getBlobRelated(String targetUuid) {
        Set<String> related = new HashSet<>();
        for (String c : this.blobClaims.getOrDefault(targetUuid, new ArrayList<>())) {
            if (!c.equals(targetUuid)) related.add(c);
        }
        return related;
    }

    /**
     * /alias 展示用：目标玩家的"主账号"——目标设备的 blob 缓存命中过的账号
     * （目标命中了谁的指纹，即它挂在谁名下）。与 {@link #getBlobRelated}（开发者 API
     * 使用的单向关联）方向相反，仅供 /alias 展示，不影响查询 API 结果。
     */
    public Set<String> getBlobOwners(String targetUuid) {
        Set<String> owners = new HashSet<>();
        for (Map.Entry<String, List<String>> e : this.blobClaims.entrySet()) {
            if (e.getValue().contains(targetUuid) && !e.getKey().equals(targetUuid))
                owners.add(e.getKey());
        }
        return owners;
    }


    /* ================================================================== */
    /*  工具                                                              */
    /* ================================================================== */

    private static Set<Long> toSet(long[] array) {
        Set<Long> set = new HashSet<>();
        for (long v : array) set.add(v);
        return set;
    }

    private static Long parseBlobId(String hex) {
        if (hex == null || hex.isEmpty()) return null;
        try { return Long.parseUnsignedLong(hex, 16); } catch (NumberFormatException e) { return null; }
    }

    private static String toHex(long id) {
        return String.format("%016x", id);
    }

    private static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
    }
}
