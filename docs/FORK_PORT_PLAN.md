# 3.4.4-fork 移植计划与差异盘点

> 本文由对两套源码的全量比对得出：附件 zip（3.4.4-fork.22）vs 本仓库 main（4.0.0，上游镜像）。
> 对比方式：两边全量解包 + 逐文件 md5；另拉上游 `v3.4.4`、`v4.0.0` 两个 tag 做三方剥离。

## 一、结论：附件比本仓库旧一个大版本

| 对象 | 本仓库 main | 附件 zip |
| --- | --- | --- |
| 版本 | 4.0.0（versionCode 2026112501） | 3.4.4-fork.22（2026112100+22） |
| 文件数 | 1172 | 1248 |
| minSdk | 34 | 33 |

附件是基于 3.4.4 的私有 fork，不是更新版。直接覆盖会丢掉 4.0.0 已具备的能力（角色/酒馆、图像生成、子代理、定时任务等），并且因包路径重构而必然编译失败。

## 二、差异数据

- zip ↔ 本仓库：仅 zip 有 542 个、仅仓库有 466 个（其中约 363 个是 4.0.0 的搬包目录重构）、内容不同 295 个。
- zip ↔ 上游 v3.4.4：fork 新增 160 个、修改 225 个、删除 29 个。

## 三、fork 独有功能

| 功能 | 文件/行数 | 备注 |
| --- | --- | --- |
| 提示词系统（预设/自定义/冲突分析/工具组） | 33 / 5541 | 需要 UI 组件配套 |
| UI 组件套件（Eta*、CapabilityCapsule、ChatTurnNavigator） | 35 / 4265 | 与 4.0.0 界面冲突最大 |
| 离线语音（Vosk / sherpa-onnx / sherpa-ncnn） | 49 | 含 7 个 .so，约 45MB |
| GitHub 账号（设备码授权、自动配 MCP） | 5 / 738 | 后端自包含 |
| 自动备份（定时全量备份） | 6 / 816 | 后端自包含 |
| 运行中注入 / 执行通知策略 | 3 / 394 | 要接 runtime 内部 |
| fork 版本号与 CI | 9 / 1480 | 见本分支已引入部分 |
| 其他（LocalToolProfile、会话分类、Markdown 数学等） | 20 | 零碎 |

## 四、已在本分支落地

- `.github/local-models.json`：离线语音模型固定版本清单（URL + sha256）。
- `.github/workflows/fork-build.yml` / `fork-release.yml` / `model-mirror.yml`：构建、发布、模型镜像。
  - 注意：`fork-release.yml` 在 push 到 main 时会触发，且需要 secret `ETA_KEYSTORE_B64` / `ETA_KEYSTORE_PASSWORD` / `ETA_KEY_PASSWORD`；
    它还传了 `-Peta.forkVersion`，而 4.0.0 的 `app/build.gradle.kts` 没有这个属性，仅当普通属性忽略，不会生效。
- `app/src/main/assets/prompt_presets/*.json`：7 个提示词预设（schema 2）。

## 五、依赖可行性实测（已核对符号声明）

| 依赖符号 | 4.0.0 是否有 |
| --- | --- |
| agent.device.BoundedRootCommandExecutor | 有 |
| agent.terminal.LinuxDistribution | 有（TerminalEnvironment.kt） |
| agent.terminal.LinuxEnvironmentPaths | 有 |
| config.Prefs | 有 |
| core.AndroidAgentLogger | 有（AgentLogger.kt） |
| data.datastore.SettingsDataStore | 有 |
| data.db.EtaDatabase | 有 |
| data.model.Mcp* | 有 |
| data.repository.McpServerRepository | 有 |
| core.safeLogType | **缺**，需一并移植 |
| ui.components.coui.*（5 个） | **缺**，fork 自建设计系统 |

因此：自动备份与 GitHub 账号的“后端”可移植，带界面的完整功能要先补 Coui 组件或改用 4.0.0 现有组件重写界面。

## 六、后续步骤

1. 自动备份（风险最低）→ 2. GitHub 账号后端 → 3. LocalToolProfile → 4. 提示词系统后端 → 5. UI 层（需设计取舍）→ 6. 离线语音（需另行上传 7 个 .so，或改为构建期下载）。
2. 每一步都在有 Android SDK 的环境跑 `./gradlew assembleDebug` 验收后再合 main；本仓库 Actions 目前从未运行过（`/actions/runs` total_count=0），建议先手动开启。
3. 仍未引入的素材：`docs/FORK_FEATURES.md`、`docs/PROMPT_SYSTEM.md`、`docs/CHANGELOG-FORK*.md`、`assets/local_speech/*`、`assets/licenses/vosk-jna/*`（共约 140KB，均不出现在现有代码路径上，不影响编译）。
