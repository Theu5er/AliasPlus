package com.altdetector;

import cn.nukkit.Player;
import cn.nukkit.event.EventHandler;
import cn.nukkit.event.Listener;
import cn.nukkit.event.player.PlayerLoginEvent;
import cn.nukkit.plugin.PluginBase;
import cn.nukkit.utils.Config;
import cn.nukkit.utils.LoginChainData;
import com.altdetector.checks.BlobDetector;
import com.altdetector.checks.ClientRandomId;
import com.altdetector.checks.DeviceId;
import com.altdetector.checks.SelfSignedId;
import com.altdetector.checks.SkinId;
import com.altdetector.bstats.Metrics;
import com.altdetector.command.AliasCommand;
import com.altdetector.util.Uuids;
import com.altdetector.checks.NetworkIdDetector;
import com.altdetector.checks.resource_pack_cache.PackDetector;
import com.altdetector.punish.PunishManager;
import com.altdetector.store.PlayerStore;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * AltDetector —— 多维度小号关联检测插件。
 *
 * <p>整合四种独立检测维度，任一命中即可关联：
 * <ol>
 *   <li><b>登录标识符</b>：device id / selfSigned id / clientRandom id（同一设备换号必然相同）</li>
 *   <li><b>NetworkID</b>：NetherNet 传输层对端标识，客户端信令自报、跨会话大概率稳定
 *       （{@link NetworkIdDetector}）</li>
 *   <li><b>资源包指纹</b>：为每个账号分配唯一资源包 UUID，客户端缓存后换号登录可检测
 *       （{@link PackDetector}）</li>
 *   <li><b>Client Blob Cache</b>：基岩客户端内置持久 blob 缓存（内容寻址、跨账号共享），
 *       为每个账号生成唯一 biome 指纹 blob，同设备换号登录时命中即关联（{@link BlobDetector}）</li>
 * </ol>
 *
 * <p>所有数据统一存储在插件目录下的 H2 数据库（{@link PlayerStore}），
 * {@code /alias <玩家名>} 一键查询全部维度（{@link AliasCommand}）。
 *
 * <p>本类只负责装配：配置初始化、模块构造、监听器与命令注册、登录事件入库。
 */
public class AltDetector extends PluginBase implements Listener {

    private Config config;
    private PlayerStore store;
    private NetworkIdDetector networkIdDetector;
    private PackDetector packDetector;
    private BlobDetector blobDetector;
    private PunishManager punishManager;
    /** 客户端资源包列表里显示的名称；图标固定读插件目录下的 icon.png（可选）。 */
    private String packName = "Test";
    private byte[] packIcon;

    /* server.properties 的 force-resources；关掉时资源包不会被强制下载，检测无意义 */
    private boolean packAllowedByServer = true;

    /* ================================================================== */
    /*  生命周期                                                           */
    /* ================================================================== */

    @Override
    public void onEnable() {
        File cfgFile = new File(this.getDataFolder(), "config.yml");
        if (!cfgFile.exists()) {
            String lang = this.getServer().getPropertyString("language", "eng");
            this.saveResource("chs".equalsIgnoreCase(lang) ? "config.zh.yml" : "config.yml", "config.yml", false);
        }
        this.config = new Config(cfgFile, Config.YAML);

        this.packAllowedByServer = this.getServer().getForceResources();
        if (!this.packAllowedByServer) {
            this.getLogger().warning("force-resources is off in server.properties; ResourcePackCache detection disabled");
        }

        String configuredName = this.config.getString("pack-name", "Test").trim();
        if (!configuredName.isEmpty()) this.packName = configuredName;
        File iconFile = new File(this.getDataFolder(), "icon.png");
        if (iconFile.isFile()) {
            try {
                this.packIcon = java.nio.file.Files.readAllBytes(iconFile.toPath());
            } catch (Exception e) {
                this.getLogger().warning("Failed to read icon.png: " + e.getMessage());
            }
        }

        // 玩家数据存 H2 内嵌库，文件放在插件目录下
        String databaseName = this.config.getString("storage.file", "aliasdb").trim();
        if (databaseName.isEmpty()) databaseName = "aliasdb";
        this.store = new PlayerStore(new File(this.getDataFolder(), databaseName));

        this.blobDetector = new BlobDetector(this, store);
        this.blobDetector.loadData();

        this.networkIdDetector = new NetworkIdDetector(this, store);

        // 资源包指纹维度：固定包池位签名实现，签名与命中都存主库 aliasdb。
        int bits = Math.max(4, Math.min(30, this.config.getInt("checks.ResourcePackCache.packs", 16)));
        this.packDetector = new PackDetector(this, store, bits, this.packIcon);
        this.packDetector.registerLoader();

        this.punishManager = new PunishManager(this, store);
        this.punishManager.start();

        this.getServer().getPluginManager().registerEvents(this, this);
        this.getServer().getPluginManager().registerEvents(this.packDetector, this);
        this.getServer().getPluginManager().registerEvents(this.packDetector.getDownloadShim(), this);
        this.getServer().getPluginManager().registerEvents(this.blobDetector, this);
        this.getServer().getPluginManager().registerEvents(this.networkIdDetector, this);

        this.getServer().getCommandMap().register("alias", new AliasCommand(this, store));

        // bStats 匿名使用统计（插件 ID 36295）；服务器可在 plugins/bStats/config.yml 关闭
        new Metrics(this, 36295);
    }

    @Override
    public void onDisable() {
        // 服务器即将关闭：同步执行所有仍在队列中的惩罚，不丢失
        if (this.punishManager != null) this.punishManager.flushAll();
        if (this.store != null) this.store.close();
    }

    /* ================================================================== */
    /*  配置重载                                                           */
    /* ================================================================== */

    /**
     * 重载配置。开关、天数、惩罚命令这些每次使用都现读配置项，重载后立即生效；
     * 包名、图标、位数在生成包时就固化了，重载不会重建包，改这些需要重启服务器；
     * Blob 的内存指纹表是按 expire 窗口载入的，改了天数必须重新加载才准。
     *
     * @return 是否成功读到配置文件
     */
    public boolean reloadConfiguration() {
        try {
            this.config.reload();
        } catch (Exception e) {
            this.getLogger().warning("Config reload failed: " + e.getMessage());
            return false;
        }

        String configuredName = this.config.getString("pack-name", "Test").trim();
        this.packName = configuredName.isEmpty() ? "Test" : configuredName;

        // 图标可能被删掉，重载时先清空再读，避免还留着旧图标
        this.packIcon = null;
        File iconFile = new File(this.getDataFolder(), "icon.png");
        if (iconFile.isFile()) {
            try {
                this.packIcon = java.nio.file.Files.readAllBytes(iconFile.toPath());
            } catch (Exception e) {
                this.getLogger().warning("Failed to read icon.png: " + e.getMessage());
            }
        }

        if (this.blobDetector != null) this.blobDetector.loadData();
        if (this.packDetector != null) this.packDetector.refreshPacks();
        return true;
    }

    /* ================================================================== */
    /*  模块开关（供检测器查询）                                            */
    /* ================================================================== */

    public boolean packEnabled() {
        return this.packAllowedByServer && this.config.getBoolean("checks.ResourcePackCache.enabled", true);
    }

    /** 资源包谎报检测：清单中带随机探测包（客户端不可能拥有），却回报全有即为谎报。 */
    public boolean resourcePackSpoofEnabled() {
        return this.config.getBoolean("checks.ResourcePackCache.spoof", true);
    }

    public boolean blobEnabled() {
        return this.config.getBoolean("checks.BlobCache", true);
    }

    public boolean skinIdEnabled() {
        return this.config.getBoolean("checks.SkinId.enabled", true);
    }

    public boolean skinIdPunishEnabled() {
        return this.config.getBoolean("checks.SkinId.punish", false);
    }

    /** BlobCache 排查日志开关，debug.blobcache=true 时输出带 [blob-debug] 前缀的详细链路。 */
    public boolean blobDebugEnabled() {
        return this.config.getBoolean("debug.blobcache", false);
    }

    public boolean deviceEnabled() {
        return this.config.getBoolean("checks.DeviceId", true);
    }

    /** 客户端资源包列表里显示的名称。 */
    public String getPackName() {
        return this.packName;
    }

    /** Blob 指纹有效期（毫秒）；配置为 0 表示不判过期。 */
    public long getBlobExpireMs() {
        return Math.max(0, this.config.getInt("expire.BlobCache", 7)) * 86400000L;
    }

    public boolean idFormatEnabled() {
        return this.config.getBoolean("checks.IdFormat", true);
    }

    /**
     * devicespoof 检测开关（config.yml 的 checks.NetworkID.spoof）。
     * NetworkID 未变而三个设备标识变了 → 判定客户端伪造。
     */
    public boolean deviceSpoofEnabled() {
        return this.config.getBoolean("checks.NetworkID.spoof", true);
    }

    /**
     * alt manager + devicespoof 检测开关（config.yml 的 checks.SkinId.spoof）。
     * SkinId 未变而三个设备标识变了 → 判定换号并伪造设备。
     */
    public boolean altManagerSpoofEnabled() {
        return this.config.getBoolean("checks.SkinId.spoof", true);
    }

    public boolean selfSignedEnabled() {
        return this.config.getBoolean("checks.SelfSignedId", true);
    }

    public boolean clientRandomEnabled() {
        return this.config.getBoolean("checks.ClientRandomId", true);
    }

    /**
     * NetworkID 维度开关：false 时登录不捕获 NetworkID（config.yml 的 checks.NetworkID）。
     * 关闭后 /alias 的 NetworkID 行因无数据自然为空，历史数据保留不清除。
     */
    public boolean networkIdEnabled() {
        return this.config.getBoolean("checks.NetworkID.enabled", true);
    }

    /* ================================================================== */
    /*  惩罚配置（供 PunishManager 查询）                                   */
    /* ================================================================== */

    /** punish.command 命令模板，支持 %player% / %uuid% 占位符。 */
    public String getPunishCommand() {
        String cmd = this.config.getString("punish.command", "ban %player% Alt account detected").trim();
        return cmd.isEmpty() ? "ban %player%" : cmd;
    }

    /**
     * 取自定义惩罚原因文本（config.yml 的 punish.reasons.<key>）。
     * 未配置或为空时回退 punish.reasons.default，再兜底 "Ban Evading"。
     */
    public String getPunishReason(String key) {
        String text = this.config.getString("punish.reasons." + key, "").trim();
        if (text.isEmpty()) text = this.config.getString("punish.reasons.default", "Ban Evading").trim();
        return text.isEmpty() ? "Ban Evading" : text;
    }

    /** 是否把每次惩罚写入 punish.log（config.yml 的 punish.log）。 */
    public boolean getPunishLogEnabled() {
        return this.config.getBoolean("punish.log", true);
    }

    /* ================================================================== */
    /*  开发者 API                                                        */
    /* ================================================================== */

    /**
     * 查询目标玩家各维度的关联账号（与 /alias 输出的各维度完全一致）。
     *
     * @param targetUuid 目标玩家 uuid（字符串形式；uuid 大小写不敏感，按存储键精确匹配）
     * @return 维度 → 关联账号 uuid 集合；维度固定为 DeviceId / SelfSignedId / ClientRandomId /
     *         NetworkID / SkinId / pack / blob 七类，集合不含目标自身，目标无记录时各集合为空
     */
    public Map<String, Set<String>> getRelatedByDimension(String targetUuid) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        String target = Uuids.normalize(targetUuid);
        if (target.isEmpty()) return result;
        Map<String, Map<String, List<String>>> ids = store.getIdentifiers();
        // networkid 与前三者同为"账号自身携带的标识符"（而非可被定向伪造的 claim），
        // 同值即关联；RakNet 玩家无此维度，数据稀疏属正常
        for (String type : new String[]{"DeviceId", "SelfSignedId", "ClientRandomId", "NetworkID", "SkinId"}) {
            Set<String> matches = new LinkedHashSet<>();
            for (List<String> group : ids.getOrDefault(type, new LinkedHashMap<>()).values()) {
                if (group.contains(target)) {
                    for (String other : group) if (!other.equals(target)) matches.add(other);
                }
            }
            result.put(type, matches);
        }

        // pack：单向 = 谁缓存了 target 的指纹（claimed_by 以 target 为键）
        Set<String> packMatches = new LinkedHashSet<>();
        for (String c : store.getPackClaims().getOrDefault(target, new ArrayList<>()))
            if (!c.equals(target)) packMatches.add(c);
        result.put("pack", packMatches);

        // blob：单向关联（谁命中了它的指纹），与 pack 一致
        result.put("blob", new LinkedHashSet<>(blobDetector.getBlobRelated(target)));
        return result;
    }

    /**
     * 开发者 API：返回 /alias 结果中全部关联小号的 uuid 并集。
     * 即 /alias 查询该玩家时会显示的所有关联账号（device / selfSigned / clientRandom /
     * 资源包指纹 / blob 指纹任一维度命中），不含目标自身。
     *
     * @param targetUuid 目标玩家 uuid（字符串形式）
     * @return 关联账号 uuid 集合，无任何关联时为空集合；目标 uuid 不存在时同样返回空集合
     */
    public Set<String> getRelatedAccounts(String targetUuid) {
        Set<String> all = new LinkedHashSet<>();
        if (targetUuid == null || targetUuid.isEmpty()) return all;
        for (Set<String> s : getRelatedByDimension(targetUuid).values()) all.addAll(s);
        return all;
    }

    /**
     * /alias 展示辅助：目标玩家的 Blob 维度"主账号"——目标设备的 blob 缓存命中过的
     * 账号（目标命中了谁的指纹）。与 {@link #getRelatedByDimension} 的 blob 维度方向
     * 相反，仅供 /alias 展示使用，不影响查询 API 的返回结果。
     */
    public Set<String> getBlobMains(String targetUuid) {
        String target = Uuids.normalize(targetUuid);
        return this.blobDetector == null || target.isEmpty()
                ? new LinkedHashSet<>() : this.blobDetector.getBlobOwners(target);
    }

    /**
     * /alias 展示辅助：目标玩家的 Pack 维度"主账号"——目标客户端缓存命中的账号
     * （目标缓存了谁的资源包指纹）。与 {@link #getRelatedByDimension} 的 pack 维度方向
     * 相反，仅供 /alias 展示使用，不影响查询 API 的返回结果。
     */
    public Set<String> getPackMains(String targetUuid) {
        Set<String> mains = new LinkedHashSet<>();
        String target = Uuids.normalize(targetUuid);
        if (target.isEmpty()) return mains;
        for (Map.Entry<String, List<String>> e : this.store.getPackClaims().entrySet()) {
            if (e.getValue().contains(target) && !e.getKey().equals(target)) {
                mains.add(e.getKey());
            }
        }
        return mains;
    }

    /**
     * 开发者 API：惩罚目标玩家及其全部关联小号（关联结果与 /alias 完全一致）。
     *
     * <p>执行方式由 config.yml 决定：
     * <ul>
     *   <li>{@code punish.command} —— 惩罚命令模板，占位符 {@code %player%}（玩家名）、
     *       {@code %uuid%}（玩家 uuid），以控制台身份执行；</li>
     * </ul>
     *
     * <p>队列每 tick 只执行一条惩罚命令，直到全部处理完毕；服务器关闭时（onDisable）
     * 所有尚未执行的惩罚会同步执行完毕，不丢失。同一账号重复调用不会重复入队。
     *
     * @param playerUuid 目标玩家 uuid（字符串形式）
     * @return 本次实际加入惩罚队列的账号数（目标 + 关联小号，去重后）
     */
    public int punish(String playerUuid) {
        return this.punishManager == null ? 0 : this.punishManager.punish(playerUuid);
    }

    /**
     * 同上，并记下触发来源。
     *
     * @param source 取 {@link PunishManager} 的 SOURCE_* 常量
     */
    public int punish(String playerUuid, String source) {
        return this.punishManager == null ? 0 : this.punishManager.punish(playerUuid, source);
    }

    /**
     * 同上，并直接指定 %reason% 的文本（多个原因用换行拼好传入）。
     *
     * @param reason 已解析好的原因文本；为空时按 source 回退到默认原因
     */
    public int punish(String playerUuid, String source, String reason) {
        return this.punishManager == null ? 0 : this.punishManager.punish(playerUuid, source, reason);
    }

    /**
     * 开发者 API：该账号是否已被惩罚过（本插件执行过惩罚命令，或已在服务器封禁列表）。
     * 供"新账号命中已惩罚账号的指纹时自动惩罚"等扩展逻辑使用。
     */
    public boolean isPunished(String playerUuid) {
        return this.punishManager != null && this.punishManager.isPunished(playerUuid);
    }

    /* ================================================================== */
    /*  登录事件：身份档案与登录标识符入库                                   */
    /* ================================================================== */

    @EventHandler(priority = cn.nukkit.event.EventPriority.LOWEST)
    public void onPlayerLogin(PlayerLoginEvent event) {
        Player player = event.getPlayer();
        String playerName = player.getName();
        String playerUuid = player.getUniqueId().toString();
        String key = Uuids.normalize(playerUuid);

        LoginChainData lcd = player.getLoginChainData();

        // 档案 + 登录标识符一次落盘：原来要写 4 次盘，语义不变
        Map<String, String> identifiers = new LinkedHashMap<>();
        List<String> idFormatReasons = new ArrayList<>();
        if (lcd != null) {
            String deviceReason = DeviceId.collect(this, lcd, identifiers);
            if (deviceReason != null) idFormatReasons.add(deviceReason);
            ClientRandomId.collect(this, lcd, identifiers);
            if (SelfSignedId.collect(this, lcd, identifiers)) idFormatReasons.add("IdFormat.SelfSignedId");
            SkinId.collect(this, lcd, identifiers, player.protocol);
        }

        store.storeLogin(key, playerName, identifiers);
        if (!idFormatReasons.isEmpty()) {
            StringBuilder reason = new StringBuilder();
            for (String reasonKey : idFormatReasons) {
                if (reason.length() > 0) reason.append('\n');
                reason.append(this.getPunishReason(reasonKey));
            }
            this.punish(key, PunishManager.SOURCE_ID_FORMAT, reason.toString());
        }

        if (skinIdPunishEnabled() && identifiers.containsKey("SkinId")) {
            Set<String> skinAlts = getRelatedByDimension(key).get("SkinId");
            if (skinAlts != null && !skinAlts.isEmpty()) {
                this.punish(key, PunishManager.SOURCE_SKIN_ID);
            }
        }

        // 进服即视为活跃：持有指纹的玩家刷新时效（内部按小时节流写盘）
        if (this.blobDetector != null) {
            this.blobDetector.touchBlob(key);
        } else {
            store.touchBlob(key);
        }
    }
}
