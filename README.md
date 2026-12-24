# SkyCraftUpdater ![GitHub Repo stars](https://img.shields.io/github/stars/yuxuanchiadm/SkyCraftUpdater?style=flat-square) ![GitHub](https://img.shields.io/github/license/yuxuanchiadm/SkyCraftUpdater?style=flat-square) ![GitHub Workflow Status](https://img.shields.io/github/actions/workflow/status/yuxuanchiadm/SkyCraftUpdater/gradle.yml?branch=master&style=flat-square) ![GitHub all releases](https://img.shields.io/github/downloads/yuxuanchiadm/SkyCraftUpdater/total?style=flat-square)

SkyCraftUpdater 为 Forge 整合包提供自动客户端更新，支持 Minecraft 1.7.10、1.12.2 和 1.16.5。服务端根据清单提供文件，客户端在启动时检查并更新。

## 功能

- SHA-256 清单更新和旧协议兼容
- 更新、删除策略及玩家 opt-out
- 服务端共享 `authKey` 验证
- 客户端可选 HTTPS（适用于 Nginx TLS 反代）

## 构建

需要 JDK 8，运行：

```bash
./gradlew :forge17:build :forge112:build :forge116:build -x test
```

产物位于各 Forge 模块的 `build/libs/` 目录。

## 快速部署

1. 服务端准备对应版本的 updater jar、`client_manifest.json`、客户端文件目录 `client/` 和更新规则 `update-rules.json`。
2. 客户端在 `mods/` 中安装对应 MC 版本的 updater jar。
3. 配置服务端 Provider 和客户端地址；需要鉴权或 HTTPS 时，再设置共享 key 与 `useHttps`。

完整构建、配置、Nginx 部署、客户端迁移及故障排查步骤见[部署与运维指南](docs/DEPLOYMENT.md)。

自 3.1.0 起的改动由 AI 编写，需求与验收由维护者负责。部署前请 review 并在目标环境验证；作者不承担因使用造成的损失。

## 开发人员

- [雨轩 (yuxuanchiadm)](https://github.com/yuxuanchiadm)
