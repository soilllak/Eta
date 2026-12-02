# 移植状态（来自 3.4.4-fork 的功能）

最后更新：2026-12-02

## 已进入 main

| 功能 | 入口 | 文件 |
|---|---|---|
| 自动备份 | 进程启动判断到期 / 开机补备 / 手动广播 | `data/repository/AutoBackupRunner.kt`、`agent/automation/AutoBackupReceiver.kt`、`EtaApp.onCreate` |
| GitHub 设备码登录 | 广播触发，通知里显示设备码 | `agent/github/GitHubDeviceFlow.kt`、`GitHubLoginFlow.kt`、`GitHubLoginReceiver.kt`、`data/repository/GitHubAccountStore.kt` |
| fork 文档与 CI | `.github/workflows/fork-*.yml`、`local-models.json`、`docs/FORK_*.md` | — |

### 自动备份

- 间隔 24h，启动时到期才跑；开机补一次。
- 输出 `Download/Eta-Backups/eta-backup-yyyyMMdd-HHmm.zip`，保留最近 7 份，单文件 > 64MB 跳过。
- 手动触发：`adb shell am broadcast -a io.github.mangi.eta.action.BACKUP_NOW -p io.github.mangi.eta`

### GitHub 登录

```bash
adb shell am broadcast -a io.github.mangi.eta.action.GITHUB_LOGIN -p io.github.mangi.eta
```

- 通知里给出 8 位设备码，点通知直接开 `github.com/login/device`。
- 授权成功后凭据存入独立 prefs，并写入 GitHub MCP 服务（`api.githubcopilot.com/mcp/`，bearer）。
- client_id 用 GitHub CLI 的公开应用；不想用时在 GitHub → Settings → Applications 里撤销即可。

## 本地构建

```bash
# Debian chroot / aarch64， JDK 25 + SDK 37.2 + Gradle 9.9.2
sh /workspace/build4.sh :app:assembleDebug
```

脚本内已处理两件事，手动构建时容易踩：

1. 启动 Gradle 前必须 `mount --bind / /` 与 `mount --bind /workspace /workspace`，否则 JDK 的 FileStore 会报 `Mount point not found`。
2. `compileSdk` 需要 platform **37.2**（minorApiLevel=2），只装 37.0 会在配置阶段失败。

## 尚未移植

| 功能 | 阻塞原因 |
|---|---|
| 提示词预设（COUI 三段式） | 33 文件 5541 行；UI 层依赖 fork 自建的 Coui / Eta* 组件，本仓没有对应实现 |
| 离线语音（Vosk / sherpa-onnx / sherpa-ncnn） | 49 文件 + 7 个原生库共约 45MB，需随仓库分发二进制 |
| UI 组件套件 | 35 文件 4265 行，与 4.0.0 现有界面冲突面积大 |
| 本地模型工具档 | 只有 2 个后端文件（可编译），缺界面入口 |

## 签名

本地只能出 **debug 签名** 包（`CN=Android Debug`）。已安装版本是 `4.0.0+ba4affb`、签名哈希 `ef502aee`，两者不同，无法覆盖安装。
要出可覆盖的正式包，需要仓库 secrets：`ETA_KEYSTORE_B64`、`ETA_KEYSTORE_PASSWORD`、`ETA_KEY_PASSWORD`，然后手动跑 `Eta Fork Release` workflow。
