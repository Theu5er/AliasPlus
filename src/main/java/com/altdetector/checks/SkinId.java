package com.altdetector.checks;

import cn.nukkit.network.protocol.ProtocolInfo;
import cn.nukkit.utils.LoginChainData;
import com.altdetector.AltDetector;
import com.altdetector.util.Hashes;
import com.google.gson.JsonObject;

import java.util.Map;

/**
 * SkinId 维度：客户端自报的皮肤标识。
 *
 * <p>默认皮肤没有 SkinId；Persona 皮肤由零件拼装、市场皮肤随套装变化，这两类都不参与采集。
 */
public final class SkinId {

    private static final String RAW_KEY = "SkinId";
    private static final String PERSONA_KEY = "PersonaSkin";
    private static final String TRUSTED_KEY = "IsTrustedSkin";

    /**
     * 首个支持 Persona（角色创建器）的版本 1.13.0，协议号 388。
     * 低版本的默认皮肤走经典皮肤系统，SkinId 语义不同；无实测基线，一律不采集。
     */
    private static final int MIN_PROTOCOL_PERSONA = ProtocolInfo.v1_13_0;

    private SkinId() {
    }

    public static boolean collect(AltDetector plugin, LoginChainData data, Map<String, String> identifiers, int protocol) {
        if (!plugin.skinIdEnabled()) return false;
        // 低于 1.13.0 的默认皮肤走经典系统，SkinId 语义不同且无实测基线，跳过采集
        if (protocol < MIN_PROTOCOL_PERSONA) return false;

        JsonObject rawData = data.getRawData();
        try {
            if (rawData == null || isSkipped(rawData)) return false;
            if (!rawData.has(RAW_KEY) || rawData.get(RAW_KEY).isJsonNull()) return false;

            String skinId = rawData.get(RAW_KEY).getAsString();
            if (skinId.isEmpty()) return false;

            String hashed = Hashes.sha256(skinId);
            if (hashed == null) return false;
            identifiers.put(RAW_KEY, hashed);
        } catch (Exception ignored) {
        }
        return false;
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
