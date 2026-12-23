package com.altdetector.punish;

import com.altdetector.AltDetector;
import com.altdetector.store.PlayerStore;
import com.altdetector.util.Uuids;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 惩罚管理器：punish API 的实现。
 *
 * <p>一次 {@link #punish(String)} 调用会收集目标玩家及其全部关联小号，
 * 逐个加入惩罚队列；后台任务每 tick 只执行一条惩罚命令（"每次惩罚只处理
 * 一个账号，直到所有都处理完为止"）。
 *
 * <p>服务器关闭（onDisable）时，所有尚未执行的惩罚同步执行完毕，不丢失。
 *
 * <p>命令模板（config.yml 的 punish.command）支持占位符：
 * <ul>
 *   <li>{@code %player%} —— 玩家名（以控制台身份执行）</li>
 *   <li>{@code %uuid%} —— 玩家 uuid</li>
 * </ul>
 */
public class PunishManager {

    /** 封禁来源：自动检测项 + 开发者手动调用。 */
    public static final String SOURCE_ID_FORMAT = "IdFormat";
    public static final String SOURCE_SKIN_ID = "SkinId";
    public static final String SOURCE_RESOURCE_PACK_SPOOF = "ResourcePackSpoof";
    public static final String SOURCE_BLOB_CACHE = "BlobCache";
    public static final String SOURCE_DEVICE_SPOOF = "DeviceSpoof";
    public static final String SOURCE_ALT_MANAGER_SPOOF = "AltManagerSpoof";
    public static final String SOURCE_MANUAL = "Manual";

    private final AltDetector plugin;
    private final PlayerStore store;

    /** 待执行惩罚队列（主线程访问；tick 任务每次最多执行一条）。 */
    private final List<PendingPunish> pending = new ArrayList<>();
    /** 已在队列中的账号，防止重复惩罚。 */
    private final Set<String> pendingUuids = new HashSet<>();

    private static final class PendingPunish {
        final String uuid;
        final String name;
        /** 触发来源，仅用于 punish.log 记录。 */
        final String source;

        PendingPunish(String uuid, String name, String source) {
            this.uuid = uuid;
            this.name = name;
            this.source = source;
        }
    }

    public PunishManager(AltDetector plugin, PlayerStore store) {
        this.plugin = plugin;
        this.store = store;
    }

    /** 启动后台消费任务：每 tick 检查一次，每次最多执行一条到期惩罚。 */
    public void start() {
        plugin.getServer().getScheduler().scheduleRepeatingTask(plugin, this::tick, 1);
    }

    /**
     * 惩罚目标玩家及其全部关联小号（/alias 同款关联结果）。
     *
     * @param playerUuid 目标玩家 uuid（字符串形式）
     * @return 本次实际加入惩罚队列的账号数（已在队列中的账号不会重复加入）
     */
    public synchronized int punish(String playerUuid) {
        return punish(playerUuid, SOURCE_MANUAL);
    }

    /**
     * 同上，并带上这次封禁的来源维度。
     *
     * @param source 触发来源，取本类 SOURCE_* 常量（保留作来源标识，不落库）
     */
    public synchronized int punish(String playerUuid, String source) {
        if (playerUuid == null || playerUuid.isEmpty()) return 0;
        String target = Uuids.normalize(playerUuid);
        if (target.isEmpty()) return 0;

        String origin = source == null || source.isEmpty() ? SOURCE_MANUAL : source;
        LinkedHashSet<String> targets = new LinkedHashSet<>();
        targets.add(target);
        targets.addAll(plugin.getRelatedAccounts(target));

        int queued = 0;
        for (String uuid : targets) {
            String name = store.displayName(uuid);
            if (!pendingUuids.add(uuid)) continue;
            pending.add(new PendingPunish(uuid, name, origin));
            queued++;
        }
        return queued;
    }

    /** 服务器即将关闭时调用：同步执行所有仍在队列中的惩罚，不丢失。 */
    public synchronized void flushAll() {
        List<PendingPunish> all = new ArrayList<>(pending);
        pending.clear();
        for (PendingPunish p : all) {
            pendingUuids.remove(p.uuid);
            try {
                execute(p);
            } catch (RuntimeException e) {
                // 关服兜底：一条失败不能连累后面还没执行的
                plugin.getLogger().warning("Punish flush failed for " + p.uuid + ": " + e.getMessage());
            }
        }
    }

    private synchronized void tick() {
        if (pending.isEmpty()) return;
        PendingPunish p = pending.remove(0);
        pendingUuids.remove(p.uuid);
        execute(p);
    }

    private void execute(PendingPunish p) {
        String safeName = safePlayerName(p.name);
        if (safeName == null) {
            plugin.getLogger().warning("Punish skipped for " + p.uuid
                    + ": player name contains quotes or braces: " + p.name);
            return;
        }
        String playerArg = safeName.indexOf(' ') >= 0 ? "\"" + safeName + "\"" : safeName;
        String cmd = plugin.getPunishCommand()
                .replace("%player%", playerArg)
                .replace("%uuid%", store.uuidOf(p.uuid));
        boolean ok;
        try {
            ok = plugin.getServer().dispatchCommand(plugin.getServer().getConsoleSender(), cmd);
        } catch (Exception e) {
            plugin.getLogger().warning("Punish command failed (" + p.uuid + "): " + e);
            return;
        }
        if (!ok) {
            plugin.getLogger().warning("Punish command not found: " + cmd);
            return;
        }
        // 命令真的执行了才打标记：之后该账号的指纹被新账号命中时，可自动惩罚新账号
        store.markPunished(p.uuid);
        if (plugin.getPunishLogEnabled()) writeLog(p);
    }

    /** 追加一条英文惩罚记录到 punish.log（在插件数据目录下）。写失败只告警，不影响封禁。 */
    private void writeLog(PendingPunish p) {
        String time = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date());
        String line = time + " | uuid=" + store.uuidOf(p.uuid)
                + " | name=" + p.name
                + " | source=" + p.source + System.lineSeparator();
        try (java.io.FileWriter writer = new java.io.FileWriter(
                new java.io.File(plugin.getDataFolder(), "punish.log"), true)) {
            writer.write(line);
        } catch (Exception e) {
            plugin.getLogger().warning("Failed to write punish.log: " + e.getMessage());
        }
    }

    /**
     * 该账号是否已被惩罚过：本插件执行过惩罚命令（Punished 标记），或
     * 服务器封禁列表里已有其当前玩家名（兼容管理员手动 /ban 的账号）。
     */
    public boolean isPunished(String playerUuid) {
        if (playerUuid == null || playerUuid.isEmpty()) return false;
        String uuid = Uuids.normalize(playerUuid);
        if (store.isPunishedFlagged(uuid)) return true;
        String name = store.displayName(uuid);
        if (name == null || name.isEmpty() || name.equals(uuid)) return false;
        try {
            return plugin.getServer().getNameBans().isBanned(name);
        } catch (Exception e) {
            return false;
        }
    }


    /** 只拦命令分词器会吃掉的字符；名字带空格时用引号包起来。 */
    private static String safePlayerName(String name) {
        if (name == null || name.isEmpty()) return null;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '"' || c == '{' || c == '}') return null;
        }
        return name;
    }
}
