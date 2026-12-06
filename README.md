# SkyCraftUpdater ![GitHub Repo stars](https://img.shields.io/github/stars/yuxuanchiadm/SkyCraftUpdater?style=flat-square) ![GitHub](https://img.shields.io/github/license/yuxuanchiadm/SkyCraftUpdater?style=flat-square) ![GitHub Workflow Status](https://img.shields.io/github/actions/workflow/status/yuxuanchiadm/SkyCraftUpdater/gradle.yml?branch=master&style=flat-square) ![GitHub all releases](https://img.shields.io/github/downloads/yuxuanchiadm/SkyCraftUpdater/total?style=flat-square)

SkyCraft 全自动 Mod 服客户端更新系统。服务端按 `update-rules.json` 生成清单
（`update.json` + SHA-256），客户端按清单下载、覆盖、删除，支持玩家 opt-out 与更新循环打断。
同时维护 1.7.10 / 1.12.2 / 1.16.5 三个 Forge 端。

## AI 生成声明

**自 3.1.0 起的全部改动由 AI 编写**（需求与验收由人类维护者负责），并经过三版本构建、
端到端回归测试、真实服务端部署验证。因为它是 AI 生成的代码，请自行 review 并充分测试后再使用；
作者不对任何损失负责。

## 构建

需要 **JDK 8**（产物是 `major version 52`，运行时可被 Java 8–26 加载），用仓库自带的 Gradle wrapper。

```bash
./gradlew :forge17:build :forge112:build :forge116:build -x test
```

| 模块 | MC 版本 | 产物 |
|---|---|---|
| `forge17` | 1.7.10 | `forge17/build/libs/Updater-1.7.10-<ver>.jar` |
| `forge112` | 1.12.2 | `forge112/build/libs/Updater-1.12.2-<ver>.jar` |
| `forge116` | 1.16.5 | `forge116/build/libs/Updater-1.16.5-<ver>.jar` |

各版本额外的加载入口见[更新时机](#更新时机)。`forge17` 的 RFB API 只在编译期用到：
`src/rfbApi/java` 是**不会打进 jar** 的存根（签名照 `javap` 抄的），不引入构建依赖，
运行时用的是 RFB 自己那份实现。

首次构建常见问题：

* `jcenter()` 已停服 —— `buildscript.repositories` 用 `maven.minecraftforge.net` + `mavenCentral()` + `gradlePluginPortal()`；
* ForgeGradle 4.1 不会自建缓存目录，报 `NoSuchFileException ...obf_to_srg.tsrg` /
  `Could not download MCP Mappings` 时，先手工建好
  `~/.gradle/caches/forge_gradle/{minecraft_user_repo,mcp_repo}/de/oceanlabs/mcp/mcp_config/<版本>/`；
* 不要在服务运行中 `cp -f` 覆盖 jar —— 用 `install ... .tmp && mv -f` 原子替换。

## 部署

| 位置 | 放什么 |
|---|---|
| 服务端实例目录 | `Updater-<mc>-<ver>.jar`、`client_manifest.json`（**必须存在**，否则 `Provider` 不启动）、`update-rules.json`（存在即启用清单自动生成） |
| 服务端 `client/` | 实际要下发的目录；哪些进清单由 `update-rules.json` 的 `include` 决定 |
| 客户端 `mods/` | 对应 MC 版本的 `Updater-<mc>-<ver>.jar` |

```bash
java -cp Updater-1.7.10-<ver>.jar org.skycraft.updater.core.Provider client client_manifest.json 0.0.0.0 80
```

服务端只用 JDK，与 MC 版本无关；但 `client/` 与清单必须对应同一个 MC 版本，不同版本各开一个实例。

## 更新规则

清单在客户端请求 `/v3/update.json` 时按需生成（5 秒节流 + 目录指纹缓存），
所以改完 `update-rules.json` 后要有人请求一次才会重新落盘。

| 本地文件 | 上一轮清单 | 服务端清单 | 行为 |
|---|---|---|---|
| 有 | 有 | 有，哈希相同 | 不动 |
| 有 | 有 | 有，哈希不同 | 覆盖 |
| 有 | 有 | 没有，且该顶层目录仍在管理范围 | **删除**（服主下架） |
| 有 | 有 | 该顶层目录已整块不在清单 | 保留并告警（只是不再管理） |
| 有 | 没有 | 没有 | 不动（玩家自己加的） |
| 没有 | — | 有 | 下载 |

同一个 mod 只保留服务端那一版，清单外的玩家 mod 一律不动。删除和下载合并成一次补丁，最多重启一次。

`update-rules.json`：

```json
{
  "autoGenerate": true,
  "name": "GT New Horizons 2.9.0",
  "include": ["mods/**"],
  "exclude": [],
  "allow": ["mods/optional-*.jar"],
  "delete": ["mods/legacy-1.7.10.jar"]
}
```

* `include` / `exclude` —— 决定什么进清单。对**已经下发过**的文件来说，`exclude` 等同于下架。
* `allow` —— 命中就永不删除，支持通配符。
* `delete` —— 拉黑名单，只认字面路径（不支持通配符），每轮都会删回来；用来清理从未进过清单的残留文件。

**玩家 opt-out**（既不下载也不删除）：`config/SkyCraftUpdater/updater.cfg` 的 `ignores`
（支持通配符，也可只写文件名），或把文件改名成 `xxx.jar.disabled` / `xxx.jar.off`。

## 更新时机

三个版本各自用平台里最早的钩子，跑的是同一套 `EarlyUpdate` / `Updater`：

| 版本 | 入口 | 时机 |
|---|---|---|
| 1.7.10 | RFB 插件 `META-INF/rfb-plugin/` | RFB bootstrap，比 falsepatternlib / gtnhlib 这些插件还早 |
| 1.12.2 | coremod（manifest `FMLCorePlugin`） | tweaker 阶段，mod 发现之前 |
| 1.16.5 | mod 构造函数 | `CONSTRUCT`，注册流程之前 |

跑完都会打上 `skycraft.updater.checked`，`ForgeMain` 据此跳过重复检查。钩子不生效时
（没装 RFB、配置还没生成、抛过异常）回退到常规路径（`before:*` → preInit / `FMLCommonSetupEvent`），
不会让游戏起不来。

两个版本特有的约束：

* **1.16.5** 构造期读不到 Forge 配置（`ConfigTracker.loadConfigs` 要等 `LOAD_REGISTRIES` 之后），
  所以那一步自己解析 `updater-common.toml`，失败的再交给 `FMLCommonSetupEvent`。
* **1.12.2** 的 `FMLSecurityManager` 只放行 `net.minecraftforge.fml.*` 包发起的 exit/halt，
  `Runtime.halt` 和 `FMLCommonHandler.exitJava` 都会抛 `ExitTrappedException`，所以退出动作
  放在 `net.minecraftforge.fml.skycraft.GameExit` 里。1.7.10 不受影响——RFB bootstrap 跑在
  SecurityManager 安装之前。

## 客户端运行时文件

全部在 `config/SkyCraftUpdater/` 下，实例根目录不再生成任何文件：

`updater.cfg`（1.16.5 为 `updater-common.toml`）、`update.json`（上一轮清单副本）、
`update-cache.json`（哈希缓存）、`update-state.json`（循环打断记录）、`update-applied.json`、
`temp/`（补丁器副本）、`skycraft-updater*.log`。

旧版本放在 `config/updater.cfg` 的配置会在首次启动时自动迁移过来（`serverIp`/`serverPort` 不会丢）。
整个目录可以删除，下次启动会重建。

## 开发人员

* [雨轩 (yuxuanchiadm)](https://github.com/yuxuanchiadm)
