package com.altdetector.checks;

import cn.nukkit.network.protocol.ProtocolInfo;
import cn.nukkit.utils.LoginChainData;
import com.altdetector.AltDetector;
import com.altdetector.punish.PunishManager;
import com.altdetector.util.Hashes;
import com.google.gson.JsonObject;

import java.util.Map;
import java.util.Set;

/**
 * SkinId 维度：客户端自报的皮肤标识。
 *
 * <p>默认皮肤没有 SkinId；Persona 皮肤由零件拼装、市场皮肤随套装变化，这两类都不参与采集。
 */
public final class SkinId {

    static final String RAW_KEY = "SkinId";
    private static final String PERSONA_KEY = "PersonaSkin";
    private static final String TRUSTED_KEY = "IsTrustedSkin";

    /**
     * 首个支持 Persona（角色创建器）的版本 1.13.0，协议号 388。
     * 低版本的默认皮肤走经典皮肤系统，SkinId 语义不同；无实测基线，一律不采集。
     */
    private static final int MIN_PROTOCOL_PERSONA = ProtocolInfo.v1_13_0;

    private SkinId() {
    }

    public static void collect(AltDetector plugin, LoginChainData data, Map<String, String> identifiers, int protocol) {
        if (!plugin.skinIdEnabled()) return;
        // 低于 1.13.0 的默认皮肤走经典系统，SkinId 语义不同且无实测基线，跳过采集
        if (protocol < MIN_PROTOCOL_PERSONA) return;

        JsonObject rawData = data.getRawData();
        try {
            if (rawData == null || isSkipped(rawData)) return;
            if (!rawData.has(RAW_KEY) || rawData.get(RAW_KEY).isJsonNull()) return;

            String skinId = rawData.get(RAW_KEY).getAsString();
            if (skinId.isEmpty()) return;

            String hashed = Hashes.sha256(skinId);
            if (hashed == null) return;
            identifiers.put(RAW_KEY, hashed);
        } catch (Exception ignored) {
        }
    }

    /**
     * 跨登录的 SkinId 伪造检测：同一账号的设备标识变了，但 SkinId 没变时判定为 Alt Manager 换号。
     * 由 NetworkIdDetector 的登录流程传入同一轮快照，避免两个监听器各自读取/保存导致比较失效。
     */
    static void checkSpoof(AltDetector plugin, String key, Map<String, String> previous,
                           Map<String, String> current, boolean deviceChanged) {
        if (!deviceChanged || !plugin.altManagerSpoofEnabled()) return;
        String before = previous.get(RAW_KEY);
        String now = current.get(RAW_KEY);
        if (before == null || now == null || !before.equals(now)) return;
        try {
            plugin.punish(key, PunishManager.SOURCE_ALT_MANAGER_SPOOF);
        } catch (RuntimeException e) {
            plugin.getLogger().warning("[Spoof] punish failed: " + e.getMessage());
        }
    }

    /**
     * SkinId 跨账号关联检测：当前登录的 SkinId 已与其他账号关联时，按配置惩罚当前账号。
     */
    public static void punish(AltDetector plugin, String key, Map<String, String> identifiers) {
        if (!plugin.skinIdPunishEnabled() || !identifiers.containsKey(RAW_KEY)) return;
        Set<String> skinAlts = plugin.getRelatedByDimension(key).get(RAW_KEY);
        if (skinAlts != null && !skinAlts.isEmpty()) {
            plugin.punish(key, PunishManager.SOURCE_SKIN_ID);
        }
    }

    /** Persona 皮肤与市场皮肤不参与采集。 */
    static boolean isSkipped(JsonObject rawData) {
        return isTrue(rawData, PERSONA_KEY) || isTrue(rawData, TRUSTED_KEY);
    }

    /** 字段缺失视为 false：老客户端可能不发这两个标志。 */
    private static boolean isTrue(JsonObject rawData, String key) {
        return rawData.has(key) && !rawData.get(key).isJsonNull() && rawData.get(key).getAsBoolean();
    }
}
