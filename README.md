# HCUnlock — 小米运动健康 Health Connect 解锁（LSPosed 模块）

[![Release](https://img.shields.io/github/v/release/Blade-gen/mi-health-healthconnect-unlock?label=Release)](https://github.com/Blade-gen/mi-health-healthconnect-unlock/releases/latest)
[![CI](https://github.com/Blade-gen/mi-health-healthconnect-unlock/actions/workflows/build-release.yml/badge.svg)](https://github.com/Blade-gen/mi-health-healthconnect-unlock/actions/workflows/build-release.yml)
[![License](https://img.shields.io/github/license/Blade-gen/mi-health-healthconnect-unlock)](LICENSE)

在**中国大陆区域**解锁小米运动健康（`com.mi.health`）的 **Health Connect** 同步，
**不改动区域设置**——大陆服务器、国行手表连接等其它逻辑完全保持原样。

> 适用目标：小米运动健康 v3.58.0（versionCode 358000，国行版）。

---

## 这是什么

三件配套能力：

| 能力 | 说明 |
|---|---|
| **HcUnlock.java（LSPosed 模块）** | 精确放行区域门控（入口 + 同步），Hook 仅作用于 Health Connect 调用栈，其余 80 处区域判断不受影响 |
| **HCUnlock 应用** | HC 授权状态展示、快捷入口、**身体成分同步**（体重/体脂率/肌肉量/水份率/骨量/基础代谢 → HC 原生类型） |
| **`perm_module`（root 开机模块）** | 解决国行 HyperOS 重启后 `android.permission.health.*` 授权清零问题（开机自动 `pm grant`） |
| **历史数据迁移脚本（`toolchain/migrate.js`）** | HC 数据库丢失/重建后，将小米运动健康历史数据（心率/步数/睡眠等）一次性迁回 |

## 快速开始

1. 下载并安装 `HCUnlock.apk`（LSPosed 模块）与可选 `HCUnlock-PermAutogrant.zip`（root 开机补授权限）。
2. 在 LSPosed 中启用模块，作用域勾选 `com.mi.health`，**重启**。
3. 打开小米运动健康 → 「我的 → 设置 → 三方数据管理」→ 授权「Health Connect」。
4. （HC 数据重建后）按[迁移指南](docs/migration-guide.md)恢复历史数据。

## 文档

| 文档 | 内容 |
|---|---|
| [模块指南](docs/module-guide.md) | 三大门控工作原理、安装与启用、实测验证、身体成分同步、本地构建、已知边界 |
| [迁移指南](docs/migration-guide.md) | 历史数据迁移脚本：**hc_db 修改风险（必读）**、为何不走应用内 API（限流/读取慢）、映射表、回滚 |

## 构建

打 `v*` tag 后由 GitHub Actions 自动编译签名发布；本地一键构建见
[模块指南 · 本地构建](docs/module-guide.md#本地构建)：

```powershell
powershell -ExecutionPolicy Bypass -File build.ps1
```

## 贡献

- **Hook 目标**随小米运动健康版本变化，改动前先在真机验证目标类与方法签名
  （参考 `module/src/java/com/mi/health/hcunlock/HcUnlock.java` 的注释与日志）；
- 所有 Hook 必须**精确作用域**：能按调用栈匹配就不要全局改，保持大陆服务器与
  国行设备逻辑不变；
- 提交信息建议 `fix:` / `feat:` / `docs:` / `ci:` 前缀。
- **不要提交**：逆向产物（`reverse/`、目标 APK）、本机工具链（`android-sdk/`）、
  构建产物（`module/out/`、`*.zip`）、任何密钥、数据库转储等本地产物
  （`toolchain/hc_db/` 等，见 `.gitignore`）。

## 项目结构

```
health/
├── module/                       # LSPosed 模块源码
│   ├── AndroidManifest.xml
│   ├── assets/xposed_init
│   ├── res/                       # Material Design 配套界面资源（布局/主题/图标）
│   └── src/java/com/mi/health/hcunlock/
│       ├── MainHook.java         # 入口（IXposedHookLoadPackage）
│       ├── HcUnlock.java         # 区域门控 Hook 的实现 + 状态回传
│       ├── BodyCompositionSync.java  # 身体成分同步编排 + 自动同步
│       ├── MiDbReader.java       # root 读取小米数据库（自适应表结构）
│       ├── HcBridge.java         # Health Connect framework API 桥接
│       ├── MainActivity.java     # 配套界面：HC 授权状态 + 快捷打开 HC + 身体同步
│       ├── HcStatus.java         # 状态持久化（SharedPreferences）
│       ├── HookStatusReceiver.java / StatusSinkActivity.java  # 备选回传通道
│       └── SuStatus.java         # root 直查 dumpsys/logcat（MIUI 下回传通道被拦截）
├── perm_module/                  # 可选：root 开机补授权限模块（Magisk/KernelSU）
├── docs/
│   ├── module-guide.md           # 模块工作原理/安装/实测/身体成分同步/构建/边界
│   └── migration-guide.md        # 历史数据迁移脚本说明（hc_db 风险、限流取舍、回滚）
├── build.ps1                     # 本地一键构建脚本（Windows）
├── .github/workflows/            # GitHub Actions：打 tag 自动构建并发布 Release
└── toolchain/
    ├── migrate.js                # 历史数据迁移脚本（详见 docs/migration-guide.md）
    ├── SqliteTool.java           # 调试用 SQLite 工具（jbang 运行）
    └── xposed-api-82.jar         # 编译期 Xposed API（CI/本地构建共用）
```

> 仓库不含逆向产物、本机工具链（android-sdk）与本地产物（toolchain/hc_db 等），
> 均已通过 `.gitignore` 排除；CI 在构建时自动下载所需工具。
