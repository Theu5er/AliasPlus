package com.altdetector.checks;

import cn.nukkit.Player;
import cn.nukkit.event.EventHandler;
import cn.nukkit.event.EventPriority;
import cn.nukkit.event.Listener;
import cn.nukkit.event.player.PlayerLoginEvent;
import cn.nukkit.utils.LoginChainData;
import com.altdetector.AltDetector;
import com.altdetector.punish.PunishManager;
import com.altdetector.store.PlayerStore;
import com.altdetector.util.Uuids;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 跨登录比对设备标识，判定客户端伪造。
 *
 * <p>三个设备标识（DeviceId / SelfSignedId / ClientRandomId）只要有一个跟上次登录不同，
 * 而某个不该变的锚点没变，就说明设备标识是被改出来的：
 * NetherNet 的 NetworkID 只在客户端重启时变，SkinId 在 devicespoof 下通常不动。
 *
 * <p>比对用 login_snapshot 表而不是 identifiers：后者每次登录都会刷新时间戳，
 * 且 NetworkID 由 {@link NetworkIdDetector} 独立写入，事件顺序不确定。
 */
public class SpoofDetector implements Listener {

    private static final String DEVICE_ID = "DeviceId";
    private static final String SELF_SIGNED_ID = "SelfSignedId";
    private static final String CLIENT_RANDOM_ID = "ClientRandomId";
    private static final String NETWORK_ID = NetworkIdDetector.DIMENSION;
    private static final String SKIN_ID = "SkinId";

    private final AltDetector plugin;
    private final PlayerStore store;

    public SpoofDetector(AltDetector plugin, PlayerStore store) {
        this.plugin = plugin;
        this.store = store;
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerLogin(PlayerLoginEvent event) {
        boolean checkNetwork = this.plugin.deviceSpoofEnabled();
        boolean checkSkin = this.plugin.altManagerSpoofEnabled();
        if (!checkNetwork && !checkSkin) return;

        Player player = event.getPlayer();
        String key = Uuids.keyOf(player);

        Map<String, String> current = new LinkedHashMap<>();
        try {
            LoginChainData data = player.getLoginChainData();
            if (data != null) {
                DeviceId.collect(this.plugin, data, current);
                ClientRandomId.collect(this.plugin, data, current);
                SelfSignedId.collect(this.plugin, data, current);
                SkinId.collect(this.plugin, data, current, player.protocol);
            }
            String networkId = NetworkIdDetector.currentNetworkId(player);
            if (networkId != null) current.put(NETWORK_ID, networkId);
        } catch (RuntimeException e) {
            return;
        }

        Map<String, String> previous = this.store.loadLoginSnapshot(key);
        if (previous.isEmpty()) {
            this.store.saveLoginSnapshot(key, current);
            return;
        }

        boolean deviceChanged = changed(previous, current, DEVICE_ID)
                || changed(previous, current, SELF_SIGNED_ID)
                || changed(previous, current, CLIENT_RANDOM_ID);

        if (deviceChanged) {
            if (checkNetwork && same(previous, current, NETWORK_ID)) {
                this.punish(key, PunishManager.SOURCE_DEVICE_SPOOF);
            }
            if (checkSkin && same(previous, current, SKIN_ID)) {
                this.punish(key, PunishManager.SOURCE_ALT_MANAGER_SPOOF);
            }
        }

        this.store.saveLoginSnapshot(key, current);
    }

    private void punish(String key, String source) {
        try {
            this.plugin.punish(key, source);
        } catch (RuntimeException e) {
            this.plugin.getLogger().warning("[Spoof] punish failed: " + e.getMessage());
        }
    }

    /**
     * 资源包谎报（ResourcePackSpoof）：清单里放了客户端不可能持有的随机 canary，
     * 正常客户端一定会先发 SEND_PACKS 请求下载；跳过下载直接回报完成即为谎报。
     *
     * <p>判定所需状态由 PackDetector 管理（资源包流程中间态），本类只负责判定与惩罚，
     * 与其他 spoof 维度共用同一个 punish 入口。
     *
     * @param hasCanary      本次清单是否附带随机 canary
     * @param requestedPacks 客户端是否发过 SEND_PACKS（请求下载）
     * @return true 表示已判定谎报并执行惩罚，调用方需中止后续流程并清理状态
     */
    public boolean checkResourcePackSpoof(Player player, boolean hasCanary, boolean requestedPacks) {
        if (!this.plugin.resourcePackSpoofEnabled()) return false;
        if (!hasCanary || requestedPacks) return false;
        this.punish(Uuids.keyOf(player), PunishManager.SOURCE_RESOURCE_PACK_SPOOF);
        try {
            player.close();
        } catch (RuntimeException e) {
            this.plugin.getLogger().warning("[Spoof] close failed: " + e.getMessage());
        }
        return true;
    }

    /** 两侧都有值且不同。任一侧缺值说明没有可比基线，不算改动。 */
    private static boolean changed(Map<String, String> previous, Map<String, String> current, String kind) {
        String before = previous.get(kind);
        String now = current.get(kind);
        return before != null && now != null && !before.equals(now);
    }

    /** 两侧都有值且相同。 */
    private static boolean same(Map<String, String> previous, Map<String, String> current, String kind) {
        String before = previous.get(kind);
        String now = current.get(kind);
        return before != null && now != null && before.equals(now);
    }
}
