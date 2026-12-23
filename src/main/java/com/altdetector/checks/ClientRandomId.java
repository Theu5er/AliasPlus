package com.altdetector.checks;

import cn.nukkit.utils.LoginChainData;
import com.altdetector.AltDetector;
import com.altdetector.util.Hashes;

import java.util.Map;

/**
 * ClientRandomId 维度：采集客户端随机标识。
 *
 * <p>取值 0 视为客户端未提供真实值（gophertunnel 在 dial.go 里同样把 0 当作未设置），
 * 不入库。该值可被手动改动，不再因取值为 0 直接惩罚，避免误判。
 */
public final class ClientRandomId {

    private ClientRandomId() {
    }

    /** 采集并写入 {@code identifiers}；取值 0 直接跳过。 */
    public static void collect(AltDetector plugin, LoginChainData data, Map<String, String> identifiers) {
        if (!plugin.clientRandomEnabled()) return;

        long clientId = data.getClientId();
        if (clientId == 0) return;

        identifiers.put("ClientRandomId", Hashes.sha256(String.valueOf(clientId)));
    }
}
