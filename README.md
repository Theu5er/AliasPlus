# Alias+

**English** | [中文](./README.zh.md)

Are you tired of the **endless alts** on your server? You tried banning them, but they just used a **VPN** or **spoofer** and **bypassed** your **IP/device ban**.

You're not alone. Over the past few years, this has been a headache for countless server owners — and **Alias+** was built for exactly this.

**Advantages:**

**Distinctive detection**
Comprehensive client-side fingerprinting that covers most clients and spoofers on the market.

**High accuracy**
Detection does not rely on non-unique evidence such as IP addresses, so results can be used for banning directly.

**Silent detection**
Detection is completely silent — alternate account users never find out why they were banned.

**Developer API**
We provide lookup and punishment APIs, so all alternate accounts can be banned in one call.

## Detection vectors

Alias+ currently detects:

- `DeviceId`
- `ClientRandomId`
- `SelfSignedId`
- `NetworkID`
- `SkinId`
- `Resource Pack Cache`
- `Blob Cache`

- `IdFormat` — malformed identifier detection
- `SkinId.punish` — Alt Manager detection
- `SkinId.spoof` `NetworkId.spoof` — Device Spoof detection
- `ResourcePackCache.spoof` — ResourcePackSpoof detection

### Fingerprint expiry

`expire.BlobCache` controls how long a fingerprint stays in the detection list (in days, default 7).
Fingerprints past their expiry are skipped when the detection list is built. Set to `0` to disable expiry.
Each join refreshes the timestamps of the fingerprints the player already holds.

**Usage:**

Enable `force-resources` in `server.properties`
Enable `nethernet` in `nukkit-mot.yml`.

```
/alias <name/uuid>      list every account related to that player
/alias -reload          reload config.yml without restarting
```

`-reload` require the `altdetector.admin` permission (op only by default).

**Notes:**

Make sure to warn players never to disclose the `DID` under Settings - Account, or the `ClientId.txt` file in the game directory — doing so risks false positives. If either has leaked, reinstall the game.

This project was built with AI assistance and is currently a beta release — bugs are possible.

## Developer API

### Integration

Add `depend: [Alias]` to your plugin's `plugin.yml`, then grab the instance.

```java
AltDetector alias = (AltDetector) getServer().getPluginManager().getPlugin("Alias");
```

### Punishment API

```java
int count = alias.punish(uuid);
```

- `uuid`: the player uuid string (`player.getUniqueId().toString()`)
- Returns: the number of accounts queued for punishment (the target itself plus every related alternate, de-duplicated)
- The punishment command is configured in `config.yml`: `punish.command` (placeholders `%player%`, `%uuid%`)

### Query API

```java
Set<String> alts = alias.getRelatedAccounts(uuid);                  // uuids of all related alternates
Map<String, Set<String>> byDim = alias.getRelatedByDimension(uuid); // grouped by vector (DeviceId/SelfSignedId/ClientRandomId/NetworkID/pack/blob)
```
