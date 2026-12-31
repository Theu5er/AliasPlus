# Alias+

[English](./README.md) | **中文**

你是否厌倦了服务器上**层出不穷的小号**？你尝试封禁他们，但它们只要**挂个VPN**或开个**DeviceSpoof**就能**绕过**你的**IP/设备封禁**

你并不孤单，在过去的几年里，这是令无数服主都头疼的问题——**Alias+** 就是为此而生的

**优势：**

**反伪装检测**

我们拥有非常全面的客户端指纹检测，可检测市面上绝大部分客户端与Spoofer

**高准确度**

不依赖 IP 等非唯一证据，理论误判概率极低，可用于连锁封禁

**静默检测**

检测完全静默，开小号的人根本不知道自己为什么被封

**开发接口**

我们提供查询与惩罚接口，可供你的插件调用快速封禁所有小号

## 检测维度

Alias+ 目前检测：

- `DeviceId`
- `ClientRandomId`
- `SelfSignedId`
- `NetworkID`
- `SkinId`
- `Resource Pack Cache`
- `Blob Cache`

- `IdFormat` — 非法标识符检测
- `SkinId.punish` — Alt Manager 检测
- `SkinId.spoof` `NetworkId.spoof` — Device Spoof 检测
- `ResourcePackCache.spoof` — ResourcePackSpoof 检测

### 指纹时效

`expire.BlobCache` 控制一条指纹在检测列表里保留多久（单位：天，默认 7）。
超过有效期的指纹在构建检测列表时会被跳过。设为 `0` 表示不判过期。
每次进服都会刷新该玩家已持有指纹的时间戳。

**使用：**

在 `server.properties` 文件中启用 `force-resources`
在 `nukkit-mot.yml` 文件中启用 `nethernet`。

```
/alias <名称/uuid>      列出与该玩家关联的全部账号
/alias -reload           重载 config.yml，不用重启
```

`-reload` 需要 `altdetector.admin` 权限（默认仅 op）。

**注意事项：**

请务必警示玩家切勿泄露游戏 设置 - 账户 下的`DID`和游戏目录下的`ClientId.txt`文件，否则将有误判风险，若已经发生，应重新安装游戏

本项目由AI辅助完成，可能存在bug。

点击[此处](https://github.com/Theu5er/AliasPlus/issues)反馈你遇到的问题。

## 开发者 API

### 接入

在你的插件 `plugin.yml` 中加入 `depend: [Alias]`，然后获取实例。

```java
AltDetector alias = (AltDetector) getServer().getPluginManager().getPlugin("Alias");
```

### 惩罚 API

```java
int count = alias.punish(uuid);
```

- `uuid`：玩家 uuid 字符串（`player.getUniqueId().toString()`）
- 返回值：加入惩罚队列的账号数量（目标本身 + 所有关联小号，已去重）
- 惩罚命令在 `config.yml` 中配置：`punish.command`（占位符 `%player%`、`%uuid%`）

### 查询 API

```java
Set<String> alts = alias.getRelatedAccounts(uuid);                  // 所有关联小号的 uuid
Map<String, Set<String>> byDim = alias.getRelatedByDimension(uuid); // 按维度分组
```
