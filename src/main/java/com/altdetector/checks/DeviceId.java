package com.altdetector.checks;

import cn.nukkit.utils.LoginChainData;
import com.altdetector.AltDetector;
import com.altdetector.util.Hashes;

import java.util.Map;

/**
 * DeviceId 维度：采集设备标识并校验格式。
 *
 * <p>开关打开时（{@code checks.IdFormat}），格式必须合法且与上报的平台吻合，
 * 否则不落库并触发惩罚。
 */
public final class DeviceId {

    private DeviceId() {
    }

    /**
     * 采集并写入 {@code identifiers}。
     *
     * @return 违规原因键（{@code IdFormat.DeviceIdA} / {@code IdFormat.DeviceIdB}），
     *         正常或跳过时返回 null
     */
    public static String collect(AltDetector plugin, LoginChainData data, Map<String, String> identifiers) {
        if (!plugin.deviceEnabled()) return null;

        String rawDevice = data.getDeviceId();
        if (rawDevice == null || rawDevice.isEmpty()) return null;

        IdFormat.Format format = IdFormat.parse(rawDevice);
        if (plugin.idFormatEnabled()) {
            if (format == IdFormat.Format.INVALID) return "IdFormat.DeviceIdA";
            if (!IdFormat.matchesPlatform(format, data.getDeviceOS())) return "IdFormat.DeviceIdB";
        }

        identifiers.put("DeviceId", Hashes.sha256(rawDevice));
        return null;
    }
}
