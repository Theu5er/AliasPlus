package com.altdetector.checks;

import cn.nukkit.Player;
import cn.nukkit.event.EventHandler;
import cn.nukkit.event.EventPriority;
import cn.nukkit.event.Listener;
import cn.nukkit.event.player.PlayerLoginEvent;
import cn.nukkit.network.session.NetherNetPlayerSession;
import cn.nukkit.network.session.NetworkPlayerSession;
import cn.nukkit.utils.LoginChainData;
import com.altdetector.AltDetector;
import com.altdetector.punish.PunishManager;
import com.altdetector.store.PlayerStore;
import com.altdetector.util.Uuids;
import org.cloudburstmc.netty.channel.nethernet.NetherNetChildChannel;
import org.cloudburstmc.netty.util.nethernet.PlayerInfo;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * NetworkID 维度：登录时捕获 NetherNet NetworkID 入库，并跨登录比对设备标识判定伪造。
 *
 * <p>NetworkID 是客户端自报的传输层对端标识（与 DeviceId 同级的信号强度：
 * 普通用户无感知，改装客户端可伪造），适合作为关联参考而非认证依据。
 * 同一 NetworkID 对应多个 uuid 即小号关联，经 {@link PlayerStore#getIdentifiers()}
 * 的 {@code NetworkID} 维度参与 {@code /alias} 与 {@link AltDetector#getRelatedByDimension}。
 *
 * <p>NetworkID 语义（Mojang 官方 NetherNet 接入指南第 9 节）：传输层对端标识，
 * 不透明字符串、唯一标识客户端，由客户端在信令请求 {@code POST /v1/join/{networkId}}
 * 的路径中自报；当前格式为 64 位无符号整数的十进制形式，官方提示未来可能改变。
 *
 * <p>RakNet 连接没有 NetworkID（协议里不存在该概念），静默跳过；
 * 核心不含 NetherNet 类时（纯 RakNet 核心、或未来版本类名漂移），
 * 读取方法返回 null 而不抛出，插件其余部分照常工作。
 *
 * <p>DeviceSpoof / AltManagerSpoof 判定基于 login_snapshot 表而不是 identifiers：
 * 后者每次登录都会刷新时间戳，且 NetworkID 由本类的 onPlayerLogin 独立写入。
 */
public class NetworkIdDetector implements Listener {

    /** 存储层 identifiers 表的 kind，与 /alias 展示标签对应。 */
    public static final String DIMENSION = "NetworkID";

    /** 客户端自报值，与 identifiers.id_value 列宽一致；超出的按"没有这个维度"处理。 */
    private static final int MAX_LENGTH = 128;

    private static final String DEVICE_ID = "DeviceId";
    private static final String SELF_SIGNED_ID = "SelfSignedId";
    private static final String CLIENT_RANDOM_ID = "ClientRandomId";
    private static final String SKIN_ID = "SkinId";

    private final AltDetector plugin;
    private final PlayerStore store;

    public NetworkIdDetector(AltDetector plugin, PlayerStore store) {
        this.plugin = plugin;
        this.store = store;
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerLogin(PlayerLoginEvent event) {
        Player player = event.getPlayer();
        if (this.plugin.networkIdEnabled()) {
            String networkId = sanitize(readNetworkId(player));
            if (networkId != null) {
                try {
                    this.store.storeIdentifier(DIMENSION, networkId, Uuids.keyOf(player));
                } catch (RuntimeException e) {
                    // 单个维度写失败不应该打断登录，其余维度照常记录
                    this.plugin.getLogger().warning("[NetworkID] store failed: " + e.getMessage());
                }
            }
        }
        checkDeviceSpoof(player);
    }

    /**
     * 跨登录比对设备标识：三个设备标识只要有一个跟上次登录不同，而 NetworkID 或 SkinId 没变，
     * 就说明设备标识被改过（DeviceSpoof / AltManagerSpoof）。
     */
    private void checkDeviceSpoof(Player player) {
        boolean checkNetwork = this.plugin.deviceSpoofEnabled();
        boolean checkSkin = this.plugin.altManagerSpoofEnabled();
        if (!checkNetwork && !checkSkin) return;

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
            String networkId = sanitize(readNetworkId(player));
            if (networkId != null) current.put(DIMENSION, networkId);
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
            if (checkNetwork && same(previous, current, DIMENSION)) {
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

    /** 只接受可打印 ASCII，避免控制字符进库或污染日志；超长的直接丢弃。 */
    private static String sanitize(String networkId) {
        if (networkId == null || networkId.isEmpty() || networkId.length() > MAX_LENGTH) {
            return null;
        }
        for (int index = 0; index < networkId.length(); index++) {
            char c = networkId.charAt(index);
            if (c < 0x21 || c > 0x7E) {
                return null;
            }
        }
        return networkId;
    }

    /**
     * 读取玩家的 NetworkID，是本插件唯一直接引用 NetherNet 内部类的地方。
     *
     * @return NetworkID；RakNet 连接、信令未附带 PlayerInfo、或核心无 NetherNet 类时为 null
     */
    private static String readNetworkId(Player player) {
        try {
            NetworkPlayerSession session = player.getNetworkSession();
            if (!(session instanceof NetherNetPlayerSession netherNetSession)) {
                return null;
            }
            NetherNetChildChannel channel = netherNetSession.getChannel();
            if (channel == null) {
                return null;
            }
            PlayerInfo info = channel.attr(NetherNetChildChannel.PLAYER_INFO).get();
            if (info == null) {
                return null;
            }
            String networkId = info.networkId();
            return (networkId == null || networkId.isEmpty()) ? null : networkId;
        } catch (Throwable t) {
            return null;
        }
    }
}
