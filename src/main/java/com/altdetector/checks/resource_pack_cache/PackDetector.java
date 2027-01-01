package com.altdetector.checks.resource_pack_cache;

import cn.nukkit.Player;
import cn.nukkit.event.EventHandler;
import cn.nukkit.event.EventPriority;
import cn.nukkit.event.Listener;
import cn.nukkit.event.player.PlayerQuitEvent;
import cn.nukkit.event.server.DataPacketReceiveEvent;
import cn.nukkit.event.server.DataPacketSendEvent;
import cn.nukkit.network.protocol.ResourcePackClientResponsePacket;
import cn.nukkit.network.protocol.ResourcePackStackPacket;
import cn.nukkit.network.protocol.ResourcePacksInfoPacket;
import cn.nukkit.resourcepacks.ResourcePack;
import cn.nukkit.resourcepacks.ResourcePackManager;
import cn.nukkit.resourcepacks.loader.ResourcePackLoader;
import cn.nukkit.utils.LoginChainData;
import com.altdetector.AltDetector;
import com.altdetector.punish.PunishManager;
import com.altdetector.store.PlayerStore;
import com.altdetector.util.Hashes;
import com.altdetector.util.Uuids;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 资源包指纹维度检测（位签名实现）。
 *
 * <p>固定包池里每个包代表一个 bit：缓存了第 i 个检测包 S_i 即 bit=1，否则 0。
 * 一台设备用一组 bit 当指纹，换号登录时读出这组 bit、查到签名归属账号即关联小号。
 * 包数固定、与账号数无关。
 *
 * <p>三种流程：
 * <ol>
 *   <li><b>新设备</b>（deviceid 未登记）：随机签名，清单按签名放 S/F，种包入缓存；</li>
 *   <li><b>老设备</b>（deviceid 已登记）：用已知签名构造清单，读回差集确认；</li>
 *   <li><b>命中</b>：判定在 SEND_PACKS 阶段（下载前），只写 pack_claims 关联，
 *       由 /alias 展示、由既有惩罚体系统一处理，本类不封禁、不踢人。</li>
 * </ol>
 */
public final class PackDetector implements Listener {

    /** 单次随机起点后的最大探测步数：小位数时覆盖全部候选，大位数时足够避开占用。 */
    private static final int MAX_SIGNATURE_PROBES = 1024;

    private final AltDetector plugin;
    /** 主库：签名表 pack_sig 与命中关系 pack_claims 都在其中。 */
    private final PlayerStore store;
    private final PackDownloadShim shim;
    private final int bits;
    /** 所有合法签名固定包含的 1 位数；缓存丢失只会减少 1 的数量。 */
    private final int signatureWeight;
    /** 本批登录已选中、但尚未写入数据库的签名，避免并发进服互相撞签名。 */
    private final Set<String> pendingSignatures = ConcurrentHashMap.newKeySet();

    /** 每个玩家本次进服：期望签名、是否种包、deviceid 哈希。 */
    private final Map<UUID, String> expectSig = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> planting = new ConcurrentHashMap<>();
    private final Map<UUID, String> deviceOf = new ConcurrentHashMap<>();
    /** 清单里实际下发的 uuid 顺序（按 bit），读签名用。 */
    private final Map<UUID, UUID[]> sentUuids = new ConcurrentHashMap<>();
    /** 本次进服 ResourcePacksInfo 实际下发的指纹包 uuid；发 ResourcePackStack 时据此过滤未下发的 S/F。 */
    private final Map<UUID, Set<UUID>> advertisedFingerprintPacks = new ConcurrentHashMap<>();
    /** 本次进服是否已在 SEND_PACKS 阶段判定过（避免 COMPLETED 重复判定）。 */
    private final Set<UUID> judged = ConcurrentHashMap.newKeySet();
    /** 本次进服清单里附带的谎报探测包 uuid（随机生成，客户端不可能拥有）。 */
    private final Map<UUID, UUID> canaryOf = new ConcurrentHashMap<>();
    /** S/F 包池当前是否已进入核心资源包索引（随开关与 reloadpack 同步）。 */
    private boolean packsRegistered;
    /** 走核心官方 loader 注册包池：/reloadpack 时核心会重新调用 loadPacks 重建索引。 */
    private final ResourcePackLoader packLoader;

    public PackDetector(AltDetector plugin, PlayerStore store, int bits, byte[] iconData) {
        this.plugin = plugin;
        this.store = store;
        this.shim = new PackDownloadShim(bits, plugin.getPackName(), iconData);
        this.bits = bits;
        this.signatureWeight = bits / 2;
        this.packLoader = () -> this.plugin.packEnabled()
                ? new ArrayList<ResourcePack>(this.shim.allPacks())
                : Collections.emptyList();
    }

    /** 下载替换层，需要在主类里注册事件。 */
    public PackDownloadShim getDownloadShim() {
        return shim;
    }

    /** 把包池 loader 注册进核心并立即刷新一次资源包索引（registerPackLoader 本身不触发加载）。 */
    public void registerLoader() {
        ResourcePackManager manager = plugin.getServer().getResourcePackManager();
        if (manager == null) return;
        try {
            manager.registerPackLoader(packLoader);
            manager.reloadPacks();
            packsRegistered = plugin.packEnabled();
        } catch (Exception e) {
            plugin.getLogger().warning("[Register] error: " + e.getMessage());
        }
    }

    /** 配置重载后若开关变化，触发核心重新加载 loader，从而增删指纹包。 */
    public void refreshPacks() {
        if (packsRegistered == plugin.packEnabled()) return;
        ResourcePackManager manager = plugin.getServer().getResourcePackManager();
        if (manager == null) return;
        try {
            manager.reloadPacks();
            packsRegistered = plugin.packEnabled();
        } catch (Exception e) {
            plugin.getLogger().warning("[Register] error: " + e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private void putMap(ResourcePackManager manager, String field, UUID key, ResourcePack value) throws Exception {
        try {
            Field f = ResourcePackManager.class.getDeclaredField(field);
            f.setAccessible(true);
            ((Map<UUID, ResourcePack>) f.get(manager)).put(key, value);
        } catch (NoSuchFieldException e) {
            plugin.getLogger().warning("[Register] missing field " + field + ": " + e.getMessage());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPackInfoSend(DataPacketSendEvent event) {
        if (event.isCancelled()) return;
        if (!plugin.packEnabled()) return;
        if (event.getPacket() instanceof ResourcePackStackPacket) {
            Player stackPlayer = event.getPlayer();
            if (stackPlayer != null) {
                filterFingerprintStack(stackPlayer, (ResourcePackStackPacket) event.getPacket());
            }
            return;
        }
        if (!(event.getPacket() instanceof ResourcePacksInfoPacket)) return;
        Player player = event.getPlayer();
        if (player == null) return;

        String deviceHash = deviceHash(player);
        String playerKey = Uuids.normalize(player.getUniqueId().toString());

        String sigByDevice = store.getPackSignatureByDevice(deviceHash);
        String sigByAccount = store.getPackSignature(playerKey);
        if (!isValidSignature(sigByDevice)) sigByDevice = null;
        if (!isValidSignature(sigByAccount)) sigByAccount = null;

        // 每个账号只在第一次进服做一次资源包检测；之后不再探测。
        // 补全只允许在"同一个 deviceid"上做：该 deviceid 已绑定签名才把 bit=1 的 S 包放回清单，
        // 缓存有就跳过（零下载）、缺了才重下补齐；换设备/取不到 deviceid 时不补全，避免把旧签名
        // 写进未绑定的新设备缓存。
        if (store.isPackDone(playerKey)) {
            Set<UUID> advertised = keepServerPacks((ResourcePacksInfoPacket) event.getPacket(), sigByDevice);
            recordAdvertisedPacks(player.getUniqueId(), advertised);
            if (sigByDevice != null) shim.manage(player);
            return;
        }

        boolean plant;
        String sig;
        if (sigByDevice != null) {
            plant = false;
            sig = sigByDevice;
        } else if (sigByAccount != null) {
            plant = false;
            sig = sigByAccount;
        } else {
            sig = randomSignature();
            if (sig == null) {
                // 签名空间已用尽：放弃本次指纹检测，不卡死登录流程；
                // 必须先剥离 loader 注册的全部 S/F 包，否则客户端会收到非法 manifest 的占位包
                plugin.getLogger().warning("[Pack] no available signature (bits=" + bits + "), skip fingerprint check");
                keepServerPacks((ResourcePacksInfoPacket) event.getPacket(), null);
                recordAdvertisedPacks(player.getUniqueId(), Collections.emptySet());
                return;
            }
            plant = true;
        }

        UUID[] order = buildManifest((ResourcePacksInfoPacket) event.getPacket(), sig, player.getUniqueId());
        if (order == null) {
            // 清单改写失败，放弃本次检测：释放占位、清理可能已注册的 canary，并剥离 S/F
            if (plant) pendingSignatures.remove(sig);
            cleanup(player.getUniqueId());
            keepServerPacks((ResourcePacksInfoPacket) event.getPacket(), null);
            recordAdvertisedPacks(player.getUniqueId(), Collections.emptySet());
            return;
        }

        Set<UUID> advertised = new HashSet<>();
        for (UUID id : order) advertised.add(id);
        recordAdvertisedPacks(player.getUniqueId(), advertised);

        String prev = expectSig.put(player.getUniqueId(), sig);
        if (prev != null) pendingSignatures.remove(prev);
        planting.put(player.getUniqueId(), plant);
        deviceOf.put(player.getUniqueId(), deviceHash == null ? "" : deviceHash);
        sentUuids.put(player.getUniqueId(), order);
        shim.manage(player);
    }

    /** 剔除全部指纹包（S+F），只留服务器自己的资源包；sig 非空时追加该签名 bit=1 的检测包做补全。 */
    @SuppressWarnings("unchecked")
    private Set<UUID> keepServerPacks(ResourcePacksInfoPacket pk, String sig) {
        Set<UUID> advertised = new HashSet<>();
        try {
            Field f1 = ResourcePacksInfoPacket.class.getDeclaredField("resourcePackEntries");
            f1.setAccessible(true);
            ResourcePack[] arr = (ResourcePack[]) f1.get(pk);
            List<ResourcePack> kept = new ArrayList<>();
            if (arr != null) {
                for (ResourcePack p : arr) {
                    if (p == null) continue;
                    UUID id = p.getPackId();
                    if (shim.seedIndexOf(id) >= 0 || shim.fillerIndexOf(id) >= 0) continue;
                    kept.add(p);
                }
            }
            if (sig != null) {
                for (int i = 0; i < bits; i++) {
                    if (i < sig.length() && sig.charAt(i) == '1') {
                        UUID id = shim.seedId(i);
                        kept.add(shim.pack(id));
                        advertised.add(id);
                    }
                }
            }
            f1.set(pk, kept.toArray(new ResourcePack[0]));
            return advertised;
        } catch (Exception e) {
            plugin.getLogger().warning("[Pack] keepServerPacks failed: " + e.getMessage());
            return Collections.emptySet();
        }
    }

    /**
     * 核发 ResourcePackStack 前，删掉未在本次 ResourcePacksInfo 里下发的 S/F 包。
     * 客户端只下载过清单里那一组，stack 若引用其余指纹包会被严格校验的客户端/代理拒绝。
     */
    private void filterFingerprintStack(Player player, ResourcePackStackPacket stack) {
        ResourcePack[] packs = stack.resourcePackStack;
        if (packs == null) return;
        Set<UUID> advertised = this.advertisedFingerprintPacks.get(player.getUniqueId());
        List<ResourcePack> kept = new ArrayList<>();
        for (ResourcePack pack : packs) {
            if (pack == null) continue;
            UUID id = pack.getPackId();
            boolean fingerprint = shim.seedIndexOf(id) >= 0 || shim.fillerIndexOf(id) >= 0;
            if (fingerprint && (advertised == null || !advertised.contains(id))) continue;
            kept.add(pack);
        }
        stack.resourcePackStack = kept.toArray(new ResourcePack[0]);
    }

    /** 记录本玩家本次清单实际包含的指纹包；空集合会清掉旧记录，stack 过滤时等同“全部剔除”。 */
    private void recordAdvertisedPacks(UUID pid, Set<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            this.advertisedFingerprintPacks.remove(pid);
            return;
        }
        this.advertisedFingerprintPacks.put(pid, ids);
    }

    /** 按签名构造清单：bit=1 放检测包 S，bit=0 放占位包 F，另加一个随机谎报探测包。返回按 bit 的 uuid 顺序。 */
    private UUID[] buildManifest(ResourcePacksInfoPacket pk, String sig, UUID pid) {
        try {
            Field f1 = ResourcePacksInfoPacket.class.getDeclaredField("resourcePackEntries");
            f1.setAccessible(true);

            // 先保留服务器自己的资源包（对齐原版 keepServerPacks），再追加指纹包；
            // 行为包原样保留，不参与指纹，也不动它
            List<ResourcePack> packs = new ArrayList<>();
            ResourcePack[] existing = (ResourcePack[]) f1.get(pk);
            if (existing != null) {
                for (ResourcePack p : existing) {
                    if (p == null) continue;
                    UUID id = p.getPackId();
                    // 指纹池里的 S/F 包先剔除，下面按本次签名重新追加
                    if (shim.seedIndexOf(id) >= 0 || shim.fillerIndexOf(id) >= 0) continue;
                    packs.add(p);
                }
            }
            UUID[] order = new UUID[bits];
            for (int i = 0; i < bits; i++) {
                boolean one = i < sig.length() && sig.charAt(i) == '1';
                UUID id = one ? shim.seedId(i) : shim.fillerId(i);
                order[i] = id;
                packs.add(shim.pack(id));
            }
            // 谎报探测包：本次进服随机 uuid 的残缺包，客户端不可能拥有；
            // 客户端若仍回报 HAVE_ALL_PACKS 即为谎报（ResourcePackSpoof）
            UUID canaryId = UUID.randomUUID();
            FingerprintPack canary = FingerprintPack.spoofCanary(canaryId, plugin.getPackName());
            registerCanary(canary);
            packs.add(canary);
            canaryOf.put(pid, canaryId);
            f1.set(pk, packs.toArray(new ResourcePack[0]));
            return order;
        } catch (Exception e) {
            plugin.getLogger().warning("[Pack] buildManifest failed, skip this login: " + e.getMessage());
            return null;
        }
    }

    /** 把谎报探测包注册进 ResourcePackManager（只进查找表，不进 resourcePacks 集合，避免出现在别人的清单里）。 */
    private void registerCanary(FingerprintPack pack) {
        ResourcePackManager manager = plugin.getServer().getResourcePackManager();
        if (manager == null) return;
        try {
            putMap(manager, "allPacksById", pack.getPackId(), pack);
            putMap(manager, "resourcePacksById", pack.getPackId(), pack);
        } catch (Exception e) {
            plugin.getLogger().warning("[Register] error: " + e.getMessage());
        }
    }

    private void unregisterCanary(UUID id) {
        ResourcePackManager manager = plugin.getServer().getResourcePackManager();
        if (manager == null) return;
        try {
            removeFromMap(manager, "allPacksById", id);
            removeFromMap(manager, "resourcePacksById", id);
        } catch (Exception e) {
            plugin.getLogger().warning("[Register] remove error: " + e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private void removeFromMap(ResourcePackManager manager, String field, UUID key) throws Exception {
        try {
            Field f = ResourcePackManager.class.getDeclaredField(field);
            f.setAccessible(true);
            ((Map<UUID, ResourcePack>) f.get(manager)).remove(key);
        } catch (NoSuchFieldException e) {
            plugin.getLogger().warning("[Register] missing field " + field + ": " + e.getMessage());
        }
    }

    @EventHandler(priority = EventPriority.LOW)
    public void onPackResponse(DataPacketReceiveEvent event) {
        if (!plugin.packEnabled()) return;
        if (!(event.getPacket() instanceof ResourcePackClientResponsePacket)) return;
        Player player = event.getPlayer();
        if (player == null) return;

        ResourcePackClientResponsePacket rp = (ResourcePackClientResponsePacket) event.getPacket();
        UUID pid = player.getUniqueId();
        String expected = expectSig.get(pid);
        if (expected == null) return; // 清单没被我们接管，不碰

        byte status = rp.responseStatus;
        UUID[] sent = sentUuids.get(pid);
        boolean plant = Boolean.TRUE.equals(planting.get(pid));

        if (status == ResourcePackClientResponsePacket.STATUS_SEND_PACKS) {
            List<String> want = extractPackEntries(rp);
            String actual = readSignature(sent, want);
            String me = Uuids.normalize(player.getUniqueId().toString());

            if (plant) {
                // 种包：登记签名。种包阶段客户端还没缓存，actual 必为全 0，登记的是服务端
                // 随机生成的 expected（已避让），设备门禁由此生效
                registerPlant(pid, me, expected);
            } else {
                // 探测：读回的签名归属别人 = 这台设备在玩别人的号 = 小号嫌疑
                String owner = isValidSignature(actual) ? store.getPackSignatureOwner(actual) : null;
                if (owner != null && !owner.equals(me)) {
                    hit(player, owner);
                }
            }
            // 标记已走过 SEND_PACKS：既是"客户端确实请求过下载"的凭据（供谎报判定用），
            // 也防止 COMPLETED 时重复判定。此处先不清理、不 markPackDone；中途退出则下次重测。
            judged.add(pid);
            return;
        }

        if (status == ResourcePackClientResponsePacket.STATUS_HAVE_ALL_PACKS
                || status == ResourcePackClientResponsePacket.STATUS_COMPLETED) {
            // 清单带了随机 canary、客户端却没走过 SEND_PACKS（没请求下载）就回报全有/完成，
            // 即为谎报。正常客户端一定会先发 SEND_PACKS。
            if (checkResourcePackSpoof(player, canaryOf.containsKey(pid), judged.contains(pid))) {
                cleanup(pid);
                return;
            }
            String me = Uuids.normalize(player.getUniqueId().toString());
            if (!judged.contains(pid)) {
                // 客户端没发 SEND_PACKS 直接回报全有/完成：按期望签名判定一次
                if (plant) {
                    // 种包路径也可能走这里（如 deviceid 缺失且客户端已有同池缓存）：签名是服务端
                    // 随机生成且已避让的，无论客户端回报什么都登记
                    registerPlant(pid, me, expected);
                } else {
                    String owner = isValidSignature(expected) ? store.getPackSignatureOwner(expected) : null;
                    if (owner != null && !owner.equals(me)) {
                        hit(player, owner);
                    }
                }
            }
            store.markPackDone(me); // 首次检测完成（下载已结束或无下载），之后不再下发指纹包
            cleanup(pid);
        }
    }

    /** 从"下发的 uuid - 客户端请求下载的 uuid"读出客户端实际缓存的签名。 */
    private String readSignature(UUID[] sent, List<String> want) {
        StringBuilder sb = new StringBuilder(bits);
        if (sent == null) {
            for (int i = 0; i < bits; i++) sb.append('0');
            return sb.toString();
        }
        for (int i = 0; i < bits; i++) {
            UUID id = sent[i];
            int seedBit = shim.seedIndexOf(id);
            if (seedBit < 0) {
                sb.append('0'); // 这一位下的是占位包 F，不算签名位
                continue;
            }
            boolean requested = want != null && want.contains(id.toString().toLowerCase());
            sb.append(requested ? '0' : '1'); // 没请求 = 本地已有 = bit 1
        }
        return sb.toString();
    }

    /**
     * 命中：把"当前玩家缓存了 owner 的签名"写入 pack_claims（claimer=当前玩家, owner=签名归属）。
     * 与 /alias 的 pack 维度方向一致，是否惩罚交给 Alias+ 既有体系，这里不封禁、不踢人、不拦包。
     */
    private void hit(Player player, String owner) {
        String me = Uuids.normalize(player.getUniqueId().toString());
        store.addPackClaim(me, owner);
    }

    /**
     * 资源包谎报（ResourcePackSpoof）：清单里放了客户端不可能持有的随机 canary，
     * 正常客户端一定会先发 SEND_PACKS 请求下载；跳过下载直接回报完成即为谎报。
     * 不主动 close：punish 走控制台 ban 命令，BanCommand 自带踢人且封禁原因正确。
     *
     * @return true 表示已判定谎报并执行惩罚，调用方需中止后续流程并清理状态
     */
    private boolean checkResourcePackSpoof(Player player, boolean hasCanary, boolean requestedPacks) {
        if (!plugin.resourcePackSpoofEnabled()) return false;
        if (!hasCanary || requestedPacks) return false;
        try {
            plugin.punish(Uuids.keyOf(player), PunishManager.SOURCE_RESOURCE_PACK_SPOOF);
        } catch (RuntimeException e) {
            plugin.getLogger().warning("[Spoof] punish failed: " + e.getMessage());
        }
        return true;
    }

    private void registerPlant(UUID pid, String me, String expected) {
        String dev = deviceOf.get(pid);
        store.registerPackSignature(me, expected, dev == null ? "" : dev);
        pendingSignatures.remove(expected);
    }

    private void cleanup(UUID pid) {
        String reserved = expectSig.remove(pid);
        if (reserved != null) pendingSignatures.remove(reserved);
        planting.remove(pid);
        deviceOf.remove(pid);
        sentUuids.remove(pid);
        judged.remove(pid);
        UUID canary = canaryOf.remove(pid);
        if (canary != null) unregisterCanary(canary);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID pid = event.getPlayer().getUniqueId();
        cleanup(pid);
        advertisedFingerprintPacks.remove(pid);
        shim.unmanage(event.getPlayer());
    }

    /**
     * 选一个未被占用的签名。全 0 / 全 1 是退化值：全 0 正是"空缓存"的读回结果，
     * 当成签名会让任何清过缓存的设备都匹配到它，直接排除。
     *
     * <p>所有签名固定为 {@code bits / 2} 个 1：缓存丢失只会减少 1 的数量，
     * 因此不会得到另一条合法签名，避免误关联。可用空间为 C(bits, bits/2)，
     * 使用随机起点 + 有界枚举，同时避让数据库已有签名和本批登录尚未入库的签名。
     * 选中即原子占位（{@link #pendingSignatures}），避免并发登录选到同一个签名；
     * 登记入库或本次登录结束时释放占位。空间耗尽返回 null，由调用方跳过本次检测。
     */
    private String randomSignature() {
        long space = binomial(bits, signatureWeight);
        if (space <= 0) return null;
        java.security.SecureRandom rnd = new java.security.SecureRandom();
        long start = rnd.nextLong(space);
        int limit = (int) Math.min(space, MAX_SIGNATURE_PROBES);
        for (int i = 0; i < limit; i++) {
            long rank = start + i;
            if (rank >= space) rank -= space;
            String sig = signatureOfRank(rank);
            if (store.getPackSignatureOwner(sig) != null) continue;
            if (!pendingSignatures.add(sig)) continue;
            return sig;
        }
        return null;
    }

    /** 按字典序反排列出固定 weight 个 1 的 bit 串。 */
    private String signatureOfRank(long rank) {
        StringBuilder sb = new StringBuilder(bits);
        int remaining = signatureWeight;
        for (int i = bits - 1; i >= 0; i--) {
            if (remaining == 0) {
                sb.append('0');
                continue;
            }
            long withOne = binomial(i, remaining - 1);
            if (rank < withOne) {
                sb.append('1');
                remaining--;
            } else {
                sb.append('0');
                rank -= withOne;
            }
        }
        return sb.toString();
    }

    private static long binomial(int n, int k) {
        if (k < 0 || k > n) return 0;
        k = Math.min(k, n - k);
        long result = 1;
        for (int i = 1; i <= k; i++) {
            result = result * (n - k + i) / i;
        }
        return result;
    }

    private boolean isValidSignature(String sig) {
        if (sig == null || sig.length() != bits) return false;
        int ones = 0;
        for (int i = 0; i < sig.length(); i++) {
            char c = sig.charAt(i);
            if (c == '1') ones++;
            else if (c != '0') return false;
        }
        return ones == signatureWeight;
    }

    private String deviceHash(Player player) {
        try {
            LoginChainData lcd = player.getLoginChainData();
            if (lcd == null) return null;
            String dev = lcd.getDeviceId();
            if (dev == null || dev.isEmpty()) return null;
            return Hashes.sha256(dev);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private List<String> extractPackEntries(ResourcePackClientResponsePacket rp) {
        List<String> uuids = new ArrayList<>();
        try {
            Field f = ResourcePackClientResponsePacket.class.getDeclaredField("packEntries");
            f.setAccessible(true);
            Object v = f.get(rp);
            if (!(v instanceof Object[])) return uuids;
            for (Object entry : (Object[]) v) {
                if (entry == null) continue;
                String s = entry.toString();
                if (s.contains("uuid=")) {
                    String u = s.substring(s.indexOf("uuid=") + 5);
                    if (u.contains(",")) u = u.substring(0, u.indexOf(","));
                    uuids.add(u.trim().toLowerCase());
                }
            }
        } catch (Exception e) {
            plugin.getLogger().warning("[Pack] extractPackEntries failed: " + e.getMessage());
        }
        return uuids;
    }
}
