*本条为中文翻译，原文：[../06-совместимость-с-приложением-omi.md](../06-совместимость-с-приложением-omi.md)*

# 与 Omi 应用的兼容性（P8）

官方 Omi 应用无法通过设置切换到自己的服务器
（`OMI_API_BASE_URL` 在构建时通过 envied 写死），但它有
**Developer Mode**，带四个 webhook 和一个配置检查端点。
УЗЕЛ 就是这些 webhook 的接收端。不需要自研 APK，也不需要克隆云端。

## 在 Developer Mode 里填什么

所有 URL 里都要替换成你自己 PC 的地址。默认情况下内核只监听
localhost（NFR-005）；要让手机能访问到它，请设置
`UZEL_HOST=0.0.0.0` 并**务必**设置 `UZEL_API_TOKEN`（见下文）——
没有 token 时，内核以非回环地址启动就直接起不来（P11）：之前在这种
模式下，全部记忆都对本地网络开放。

| 应用中的字段 | URL |
|---|---|
| Audio bytes | `http://<IP-ПК>:8770/omi/audio?uid=omi-1&sample_rate=16000&token=<UZEL_API_TOKEN>` |
| Realtime transcript | `http://<IP-ПК>:8770/omi/transcript?uid=omi-1&token=<UZEL_API_TOKEN>` |
| Conversation events | `http://<IP-ПК>:8770/omi/conversation?uid=omi-1&token=<UZEL_API_TOKEN>` |
| Days summary | `http://<IP-ПК>:8770/omi/day-summary?uid=omi-1&token=<UZEL_API_TOKEN>` |
| Setup check | `http://<IP-ПК>:8770/omi/setup?token=<UZEL_API_TOKEN>` |

音频发送间隔直接在 audio bytes 字段里用逗号指定：
`URL,секунды`（即 URL,秒数），例如 `http://192.168.1.10:8770/omi/audio?uid=omi-1&sample_rate=16000&token=секрет,5`
—— 每 5 秒一批。

应用会发送 16 kHz 和 8 kHz 的音频：后者 УЗЕЛ 自己升采样一倍。
其它采样率会被拒绝（响应为 `{"accepted": false, "reason": "sample_rate"}`）。

## 为什么要 token

`UZEL_API_TOKEN`（P11）保护**整个**内核，`/health` 除外：`/ingest`、
`/privacy/*`、`/ui/api/*` 以及 `/omi` 分区都算在内。token 通过
query 参数 `?token=секрет` 传递，或用请求头 `Authorization: Bearer ***`

单独的 `UZEL_OMI_TOKEN` 是可选的第二道锁，专门锁 `/omi`：
设定了 → Omi 的 webhook 必须同时出示它。多数情况下一个
`UZEL_API_TOKEN` 就够了。

要整体关闭 `/omi` 分区：`UZEL_OMI_ENABLED=false` —— 所有 `/omi/*`
都会返回 404。

## 有什么会进入数据库

- 来自 webhook 的语句会被标记为后端 **`omi-cloud`**：转写是 Omi 云端
  做的，而不是我们本地的流水线。
- 重复的 webhook 不会造成数据重复：语句和对话按外部标识符
  查找。
- 隐私开关对 webhook 同样生效：开启「隐私」时，音频不会落到磁盘，
  转写和对话也不会写入（响应为
  `{"accepted": false, "reason": "<код>"}`，状态码 200 —— 这样应用
  不会重试、也不会卡住）。
- 日汇总以文件形式落到 `<data_dir>/omi/сводка-<uid>-<дата>.json`；
  Obsidian 里的日笔记由我们自己的导出完成。

## 诚实的警告

Omi 应用**依然**会把音频发到自己的云，并且消耗订阅分钟数：
Developer Mode 只是增加了 webhook，并没有取消 Omi 自己的流水线。
这条路是为了在自研 APK 出现之前就能用上 УЗЕЛ，而不是为了摆脱云端。
离线 —— 只能用自己的桥接（`bridge/uzel_bridge`）。

## 如果同时开启两个文本 webhook

`Realtime transcript` 在对话进行中发送字词，`Conversation events` 发送
完整的成品对话，包含同样的字词以及 Omi 云端的解析。
两者同时开启，同一批内容会被送来两遍。

УЗЕЛ 自己会处理这个：当整段成品对话到达时，同一时间段（±5 分钟）内的流式
语句会被标记原因 **`omi_superseded`** 并归入 `rejected` —— 文本仍留在
数据库里，但不再进入日笔记和分组。被抵消的数量可以在 webhook 的响应里看到
（`"superseded": N`），也在质量报告里（`uzel quality-report`）。

如果不想要这一套 —— 就**只**开启 `Conversation events`：
它自带成品标题、概览和任务。
