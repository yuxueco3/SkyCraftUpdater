# SkyCraftUpdater 部署与运维指南

本文说明服务端部署、更新规则、客户端配置、共享 key、Nginx HTTPS，以及如何向已有客户端发布更新。

## 1. 项目结构与构建

项目包含一个共享更新核心和三个 Forge 客户端入口：

| 模块 | Minecraft 版本 | 构建产物 |
|---|---|---|
| `forge17` | 1.7.10 | `forge17/build/libs/Updater-1.7.10-<版本>.jar` |
| `forge112` | 1.12.2 | `forge112/build/libs/Updater-1.12.2-<版本>.jar` |
| `forge116` | 1.16.5 | `forge116/build/libs/Updater-1.16.5-<版本>.jar` |

需要 JDK 8，使用 Gradle Wrapper 构建：

```bash
./gradlew :forge17:build :forge112:build :forge116:build -x test
```

新加的 `authKey` 和 `useHttps` 需要客户端使用包含这些配置的新版 jar。服务端 Provider 只提供 HTTP；需要 HTTPS 时由 Nginx 终止 TLS，再转发到 Provider。

构建注意事项：

- `forge17` 的 RFB API 通过 GTNH Maven 以 `compileOnly` 引入（首次构建需可访问 `nexus.gtnewhorizons.com`），不会打进 jar；运行时使用 RFB 自带实现。
- 若 ForgeGradle 报 `NoSuchFileException ...obf_to_srg.tsrg` 或 MCP mappings 目录缺失，按错误提示补齐 Gradle 的 `forge_gradle` 缓存目录后再构建。
- 不要在 Provider 正运行时直接覆盖 jar。先写临时文件，再原子替换，例如 Linux 上使用 `install Updater.jar Updater.jar.tmp && mv -f Updater.jar.tmp Updater.jar`。

## 2. 服务端部署

服务端实例目录至少准备：

| 路径 | 用途 |
|---|---|
| `Updater-<mc>-<版本>.jar` | Provider 程序；服务端只需 JDK，不要求安装对应 Minecraft |
| `client_manifest.json` | 旧协议清单，Provider 启动时要求存在 |
| `client/` | 实际下发给客户端的文件 |
| `update-rules.json` | 可选；放在 `manifestPath` 所在目录，存在且 `autoGenerate=true` 时按需生成 v3 清单 |
| `update.json` | v3 清单；放在 `manifestPath` 所在目录，可由规则自动生成，也可手动生成 |

不同 MC 版本的客户端内容和清单必须分开管理。独立 CLI 启动示例：

```bash
java -cp Updater-1.7.10-<版本>.jar \
  org.skycraft.updater.core.Provider client client_manifest.json 0.0.0.0 8080 [authKey]
```

CLI 可在端口后追加可选 `authKey`。如果通过 Bukkit 或 Velocity 插件启用 Provider，则使用 `plugins/SkyCraftUpdater/config.yml` 配置 `updater.clientPath`、`manifestPath`、`listenIp`、`listenPort` 和 `authKey`。配置示例见 [`config.yml`](../common/src/main/resources/config.yml)。

```yaml
updater:
  enableProvider: true
  clientPath: client
  manifestPath: client_manifest.json
  listenIp: 0.0.0.0
  listenPort: 8080
  authKey: "替换为随机共享 key"
```

`listenIp` 是 Provider 实际绑定的地址。若前面有 Nginx，确保这个地址和端口能被 Nginx 访问；不要把内部 Provider 端口作为公网客户端入口。

## 3. 更新规则与清单

推荐在服务端实例目录放 `update-rules.json`：

```json
{
  "autoGenerate": true,
  "name": "我的整合包",
  "include": ["mods/**", "config/**", "shaderpacks/**", "resourcepacks/**"],
  "exclude": ["config/jei/**"],
  "allow": ["mods/optional-*.jar"],
  "delete": ["mods/old-mod.jar"]
}
```

- `include` / `exclude` 决定服务端将哪些文件放进清单。对客户端以前已管理的文件，如果其顶层目录仍在管理范围内，文件被排除或下架后会按更新策略移除；整个顶层目录停止管理时则保留客户端文件。
- `allow` 是删除保护规则，支持通配符。
- `delete` 指定要删除的普通文件，只接受字面路径。目录和受保护文件会跳过。同一 mod 的替换保护优先于显式删除。
- 同一路径同时匹配 `include` 和 `delete` 时，`delete` 优先，不会先下载再删除并循环重启。
- 清单在客户端请求 `/v3/update.json` 时按需生成；生成有节流和目录指纹缓存。更新文件后通常下一次客户端请求即可触发重建，原地改文件内容或深层子目录（深度 ≥ 3）的变更，兜底全量扫描最多可能延迟约一分钟。
- 已发布清单中有文件临时缺失时，Provider 返回 503，避免客户端误判为下架。自动生成模式下，服务端需在间隔至少 60 秒的两次扫描中确认同一批文件仍缺失，才发布相应的移除。明确写在 `delete` 中的文件和手动生成的新清单不经过这段等待。若全部文件都不匹配，仍会拒绝生成空清单。发布耗时较长时建议在单独的目录准备好完整内容再切换。
- 保留 `client_manifest.json` 用于 Provider 启动和旧协议兼容。只有客户端没有本地 v3 清单且服务端明确返回 404 时，才会尝试旧协议。清单格式错误、服务端故障和鉴权失败都会跳过本轮。已经使用 v3 的实例如需主动切回旧协议，请先备份并核对镜像范围，再移走本地 `config/SkyCraftUpdater/update.json`。旧协议会删除镜像目录内多余的文件。
- updater 自己的 `config/SkyCraftUpdater/` 状态、缓存、清单副本、`temp/` 和日志会被清单生成器默认排除；客户端也会拒绝同步这些运行时路径。`updater.cfg` / `updater-common.toml` 仍可纳入分发。

客户端只管理清单范围内的文件。`ignores`、`.disabled` 和 `.off` 可用于客户端选择退出单个文件的管理。若把某个配置文件加入 `include`，服务端下发的版本会覆盖客户端对应文件；不要把玩家希望自行保留的配置纳入管理。

客户端按本轮清单重新判断每个删除任务。同一 mod 的替换需要相同的 `modid`，只有在可用替代文件已经就绪或下载、校验并落盘成功后才删除旧版。v3 的独立删除可以继续执行。旧协议无法从清单直接得知 modid，下载失败时会推迟普通删除，更新器自身则根据已验证的 JAR 元数据判断。空的旧协议分类会被跳过。

普通文件删除连续失败 3 次会停止重试。下载只有实际尝试失败才计数，连续失败 2 轮后，相同内容会停止自动重试。解决问题后可以移走 `update-state.json` 重新检查。旧版记录的删除计数本身不再授权删除。若原来的普通文件要改为目录，原文件必须处于允许删除的范围内，补丁器会先暂存并验证新目录里的文件，失败时保留原文件。

## 4. 客户端配置

配置文件位置：

| 客户端 | 配置文件 |
|---|---|
| 1.7.10 / 1.12.2 | `config/SkyCraftUpdater/updater.cfg` |
| 1.16.5 | `config/SkyCraftUpdater/updater-common.toml` |

常用项：

| 配置 | 含义 |
|---|---|
| `serverIp` | 更新服务主机名或 IP；HTTPS 应填写证书匹配的域名 |
| `serverPort` | Provider 或 Nginx 对客户端开放的端口 |
| `authKey` | 与服务端相同的共享 key；默认空字符串 |
| `useHttps` | 是否使用 HTTPS；默认 `false`，保持 HTTP 兼容 |
| `enableUpdate` | 是否启用客户端自动更新 |
| `ignores` | 不下载也不删除的文件规则 |

1.7.10 / 1.12.2 的 `updater.cfg`（位于 `general` 区域）：

```properties
S:serverIp=update.example.com
I:serverPort=443
S:authKey=替换为随机共享key
B:useHttps=true
```

1.16.5 的 TOML：

```toml
[general]
serverIp = "update.example.com"
serverPort = 443
authKey = "替换为随机共享key"
useHttps = true
```

客户端在启动早期读取这些选项。HTTPS 使用 JVM 默认的证书链和主机名校验；证书不受信任或域名不匹配时更新会失败，不会自动降级到 HTTP。自签证书需要将 CA 正确加入客户端所用 Java 的信任库，不要通过关闭证书校验绕过错误。

## 5. 共享 key 验证

客户端和 Provider 都使用此修订版时，`authKey` 可以包含中文。可打印 ASCII 默认按原样发送。包含非 ASCII 字符或以保留前缀 `scu-utf8:` 开头的值会编码成带前缀的 UTF-8 Base64 请求头。此编码只解决传输兼容性，公网仍需 HTTPS。混用旧版时请先使用不以此保留前缀开头的可打印 ASCII 密钥。

服务端 `authKey` 非空时，Provider 对所有更新端点要求请求头 `X-SkyCraft-Updater-Key` 与配置匹配，否则返回 HTTP 401。客户端必须填写同一个 key；key 为空时服务端不启用验证，以兼容旧部署。Bukkit/Velocity 的 `requireUpdater` 是玩家进服时检查 updater mod 是否存在，和 HTTP key 验证相互独立。

这是共享凭证，不是每位玩家独立身份认证；客户端必须持有 key，所以 key 可能被复制。HTTP 模式会明文传输 key，公网部署应同时启用 HTTPS。

## 6. Nginx HTTPS 反向代理

Nginx 负责 TLS 终止，Provider 后端仍使用 HTTP。以下示例假设 Nginx 能访问本机 `127.0.0.1:8080`：

```nginx
server {
    listen 443 ssl;
    server_name update.example.com;

    ssl_certificate     /path/to/fullchain.pem;
    ssl_certificate_key /path/to/privkey.pem;

    location / {
        proxy_pass http://127.0.0.1:8080;
        proxy_set_header Host $host;
        proxy_set_header X-SkyCraft-Updater-Key $http_x_skycraft_updater_key;
        proxy_buffering off;
    }
}
```

把 `server_name` 和客户端 `serverIp` 设为证书覆盖的域名，客户端端口设为 443、`useHttps=true`。服务端 `authKey` 和客户端 `authKey` 必须一致。配置完运行 `nginx -t` 检查，再 reload Nginx。公网只需要开放 HTTPS 入口；Provider 后端端口应限制为 Nginx 可访问。

## 7. 如何更新其他人的客户端

1. 把准备发布的 mod、资源包等文件放进服务端 `client/` 目录，并确认 `update-rules.json` 的 `include` 覆盖这些路径。
2. 如需升级 updater 本身，把对应版本的新版 updater jar 放入服务端 `client/mods/`，确保 manifest 会包含它。
3. 客户端玩家下次启动时，updater 会在 Forge 加载前比较清单并获取差异。在线运行中的 mod 不会被热替换。
4. 有文件需要变更时，独立补丁器会在游戏退出后完成下载和替换；玩家需要再次启动游戏才能进入新版本。更新器不会在补丁完成后自动重启 Minecraft。

### 发布 HTTPS/key 改动的迁移顺序

旧版 updater 不认识 `authKey` / `useHttps`，也不会发认证头。若先让服务端强制 key，旧客户端会得到 401，无法下载新 updater 或新配置。推荐顺序：

1. 先让服务端保持 `authKey` 为空，并暂时保留旧客户端可访问的更新入口。
2. 发布新版 updater；如要自动下发客户端配置，可把对应配置文件纳入管理清单。注意这会覆盖客户端该配置文件。
3. 等客户端更新并重新启动后，再启用服务端非空 `authKey`，并将客户端切到 HTTPS。
4. 若不能接受迁移期间的 HTTP 明文窗口，就不要用旧 updater 在线引导迁移；通过可信启动器、私下分发或其他安全渠道预先发新版 jar 和配置，再启用强制认证。

## 8. 客户端更新时机与本地数据

三个 Forge 版本都尽量在 mod 加载前检查更新：

| 版本 | 入口 | 检查时机 |
|---|---|---|
| 1.7.10 | RFB 插件 | RFB bootstrap |
| 1.12.2 | coremod | mod 发现前的 tweaker 阶段 |
| 1.16.5 | mod 构造函数 | `CONSTRUCT` 阶段 |

早期钩子不可用时会回退到正常 Forge 生命周期，不应因更新检查失败而阻止游戏启动。1.16.5 的 Forge 配置加载得较晚，因此 early check 会自行读取 TOML；1.12.2 的 Forge 安全管理器对退出调用有限制，项目使用 Forge 包内的退出入口。

客户端数据都放在 `config/SkyCraftUpdater/`：

- `updater.cfg`（1.16.5 为 `updater-common.toml`）
- `update.json`、`update-cache.json`、`update-state.json`、`update-applied.json`
- `temp/` 补丁器副本及 `skycraft-updater*.log`

删除哈希缓存只会让下一次重新计算哈希。旧位置 `config/updater.cfg`（1.16.5 为 `config/updater-common.toml`）中的配置会迁移到新目录，`serverIp` / `serverPort` 会保留。整个运行时目录可以删除，客户端下次启动会重建。

## 9. 常见问题

| 现象 | 检查项 |
|---|---|
| HTTP 401 | 服务端和客户端 `authKey` 是否完全一致；服务端是否刚启用 key，而客户端仍是旧 updater |
| HTTPS 握手失败 | 客户端是否填写 HTTPS 端口和证书域名；证书链是否被客户端 Java 信任 |
| Connection refused / Provider 不能启动 | 监听地址、端口、Nginx upstream 是否可达；`client_manifest.json` 是否存在且为有效文件 |
| `/v3/update.json` 返回 404 | 确认是否为旧协议部署。已有本地 v3 清单的客户端会保留现状 |
| `/v3/update.json` 返回 503 | 核对规则、清单及源文件，查看 Provider 日志。短暂缺失可能正在等待下次扫描确认 |
| 文件下载 404 | 清单中列出的文件是否真的存在于服务端 `client/` 下 |
| 文件下载 500 / manifest stale | 服务端清单和磁盘文件内容不一致，检查自动生成是否启用及服务端日志 |
| 客户端启动后退出 | 可能正在等补丁器更新；完成后再次启动游戏 |
