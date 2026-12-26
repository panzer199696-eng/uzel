*本条为中文翻译，原文：[README.md](README.md)*

# UZEL — 本地 AI 吊坠

[![Русский](https://img.shields.io/badge/язык-Русский-red)](README.ru.md) · **Русский → [README.ru.md](README.ru.md)**

> *Uzel* 在俄语中是“结”的意思：用来记事的结 · 网络节点 · 结构连接。

一个可穿戴的录音伴侣。胸前的吊坠录制音频，你的 PC 转写它，从对话中提取事实和任务，
把笔记放进 Obsidian，再通过 MCP 把记忆交给任何智能体。**音频及其分析永远不会离开你的
电脑。** 代码里确实有云端后端，但它们默认关闭，而且每一个都明确标注为云端。

这是对 Omi 这类吊坠的回应：同样的想法，但没有订阅、也没有别人的服务器，支持英语和俄语
（其他任何语言都通过添加翻译文件接入）。项目的原则见
**[MANIFESTO.en.md](MANIFESTO.en.md)**（[俄语版](MANIFESTO.md)）。

## 状态（27.10.2026）

| 部分 | 版本 | 状态 |
|---|---|---|
| 吊坠固件 | 0.1.2 | 自研，从 Omi DK2 2.0.10 发展而来。无嗡声的干净音频、加密链路、在空中升级，已在吊坠上分别从 PC 和手机验证过 — [firmware/](firmware/README.en.md) |
| 外壳 | v2.4 | 已在 PC 上计算并检查（闭合网格、装配、夹子行程），已导出用于打印。**尚未打印** — [hardware/case-v2/](hardware/case-v2/HANDOFF.md) |
| Android 客户端 | 0.3.1 | 自研，Kotlin 编写：来自吊坠的音频、暂存队列、当日页面、笔记、吊坠固件更新 — [bridge/android/](bridge/android/README.en.md) |
| PC 核心 | 0.9.0 | Python：接入、VAD、转写、分析、存储、导出、托盘窗口、MCP。900 多个 pytest 测试，无需网络 |

## 它能做什么

| | |
|---|---|
| **音频接入** | 吊坠通过 BLE 经手机或直接经 PC，`POST /ingest`（PCM）和 `/ingest/opus`，Omi 应用 webhook |
| **分段** | Silero VAD → 话轮 → 按停顿合并成对话 |
| **转写** | 在你自己的显卡上跑 faster-whisper `large-v3`（`int8_float16`，约 2 GB 显存），语言自动识别或固定 |
| **分析** | 同一台 PC 上的 Ollama（默认 `qwen3:8b`）：摘要、带时间戳的事实、带支撑引文的任务 — 用界面语言输出 |
| **质量过滤** | 八条规则对抗垃圾和幻觉，`uzel.cmd quality-report` |
| **存储** | SQLite + Qdrant（嵌入式模式）用于语义搜索 |
| **导出** | Obsidian 里的一天笔记、任务写入收件箱文件、每日报告 |
| **隐私** | 手动静音、暂停、安静时段；被静音的音频**在写入磁盘之前**就被丢弃 |
| **PC 窗口** | `/ui` + 窗口 + 托盘图标 + 开机自启，英语或俄语 |
| **MCP** | 七个只读工具：搜索、对话、当日、事实、任务 |

流水线分成两趟：一趟廉价的常驻任务（队列 → VAD → 话轮，GPU 完全不碰）和一趟夜间批处理
（转写 → 对话 → 分析 → 导出）。原因很简单：6 GB 显存没法同时装下 whisper 和分析模型。

## 尚未验证的部分

依赖这个项目之前先读这一节。

- **识别质量（WER）没有测量。** 工具已经就绪
  （`uzel.cmd wer`、[tests/wer/](tests/wer/README.md)），但没有带逐字转写的参考录音。英语识别
  在真实对话上根本没试过。
- **转写速度不确定。** 同一套硬件上的两次测量相差八倍（RTF 0.091 和 0.78），原因没找到。请把
  速度余量当作未知。
- **吊坠续航没有用电流表测量过。** “比 Omi 长一倍”这类目标还没被证实。
- **外壳 v2.4 没有打印**，也没有在板子上试装过。
- **Android 只在一部手机上验证过**（OPPO Find N5，ColorOS）。在其他固件上系统可能会杀掉后台服务。
- **没有做过带报告的、正式的全天佩戴测试。**
  作者自 2026 年 10 月起在真实对话中佩戴吊坠，但这不算测量。
- **质量过滤没有校准**：`UZEL_QUALITY_ENFORCE=false`，阈值目前还只是假设。
- **PC 部分只在 Windows 11 上验证过。** 没有 iOS 客户端。
- **空中固件更新没有签名**（Legacy DFU，只校验 CRC）。唯一的保护是引导加载程序只能从已配对设备
  经加密链路进入。
- 在[架构](docs/zh/01-架构.md)计划中，以下内容**尚未完成**：IMU 手势、长达数小时的 flash 缓冲
  （吊坠现在在链路断开时保留 2 秒音频）、说话人分离、webhook、Docker。
- `docs/` 里大部分设计文档是俄语；安装指南、吊坠制作指南、Android 和固件的 README 有英文版。

## 录制对话与法律

吊坠听到的不只是你。当你录音时，别人说的话也由你负责。

- **告诉你交谈的对象**你在录音。吊坠上的 LED 不能代替这句话。
- **遵守你所在国家的法律**，涉及对话录制、隐私和个人数据。很多国家要求所有参与者同意。
  别人的对话和声音是他们的个人数据。
- 在没人预期被录的地方关掉录音：医生那里、谈判中、别人家里。“Privacy”按钮、暂停和定时安静
  时段就是为此准备的。
- 如果你启用了云端后端，你就是在把别人的对话发给第三方。

本项目按“原样”提供（见 [LICENSE](LICENSE)）。怎么使用这个设备由你决定。

## 安装 PC 部分

从空文件夹到能用的核心，一步一步来：
**[docs/en/07-install.md](docs/en/07-install.md)**。简而言之（Windows，Python 3.12）：

```powershell
git clone https://github.com/panzer199696-eng/uzel.git uzel
cd uzel
py -3.12 -m venv .venv
.venv\Scripts\python.exe -m pip install -r requirements.txt
.venv\Scripts\python.exe -m pip install -e . --no-deps
mkdir %USERPROFILE%\uzel-data
copy .env.example %USERPROFILE%\uzel-data\.env
.venv\Scripts\python.exe -m pytest -q
uzel.cmd serve              # http://127.0.0.1:8770/ui
```

## 制作吊坠

零件清单、接线、焊接、外壳打印、引导加载程序和固件都在
**[docs/en/09-build-the-pendant.md](docs/en/09-build-the-pendant.md)** 里有描述。
你已经有的 Omi 吊坠同样可用：桥接程序原样就能带它工作。

## 现成的构建产物

它们放在仓库的 **Releases** 里：
- 固件：`uzel-fw-<version>.uf2`（通过线缆）、`.hex`（从 PC 空中升级）、`-dfu.zip`（从手机空中升级）；
- Android 客户端：**用调试密钥签名的** APK。详情见
  [bridge/android/README.en.md](bridge/android/README.en.md)；
- 外壳：`uzel_case_v<version>_plate.3mf`，如果有发布的话。否则用仓库里的脚本构建。

## 语言

界面和输出是英语或俄语：`/ui` 窗口、托盘、CLI、MCP 回答、Obsidian 笔记 —— 而且**摘要、事实和
任务都用界面语言书写**，即使对话本身是另一种语言。转写文本保持原语言逐字不变。

| 什么 | 怎么切换 |
|---|---|
| 界面语言 | `/ui` 窗口标题栏里的切换开关（保存在 `UZEL_DATA_DIR\language.txt`），或 `.env` 里的 `UZEL_LANG=en` / `ru` / `auto`；`auto` 表示系统语言（如果有翻译），否则用英语 |
| 识别语言 | `UZEL_STT_LANGUAGE=auto`（由 whisper 检测）或一个 whisper 代码：`en`、`ru`、…… 如果你只讲一种语言，就明确设定它 |
| Android 客户端 | 跟随手机语言；在 Android 13+ 上还可以在应用的 Settings → Language 里设置 |

在 `auto` 识别模式里，短语段（不足 4 秒）会借用同一批次中已被可靠识别的长语段的语言：
在 1–3 秒的片段上 whisper 经常搞错语言。

**添加一门语言**（以德语、代码 `de` 为例）：
1. 把 `core/uzel/locales/en.json` 复制成 `core/uzel/locales/de.json` 并翻译其中的值。不要动键名
   和 `{…}` 参数。同一个文件里还放着分析提示词（`nlu.prompt.*`：保留 JSON schema，
   “用德语写”）、星期名称、“空”词和用于分析的截止线索、whisper 幻觉停止短语
   （`stt.hallucination.*`）以及 Obsidian 文件夹名。`pytest tests/test_i18n.py` 会检查键名和
   参数是否一致。
2. Android：把 `bridge/android/app/src/main/res/values/strings.xml` 复制成
   `values-de/strings.xml`，翻译它，把 `de` 加进 `res/xml/locales_config.xml`。
   `gradlew :core:test` 会检查两边是否对齐。
3. 复数形式：在语言目录里用一个含 `one/few/many/other` 的对象；`ru`、`uk`、`be` 用复数规则，
   其余语言用 “one/other”，规则在 `core/uzel/i18n.py` 里。

## 与 Omi 的区别

一个诚实的对比：左边是 Omi 今天做的，右边是 UZEL 里**已经能用**的，而不是计划中的。

| | Omi | UZEL |
|---|---|---|
| 音频在哪里处理 | 云端 | 完全在你的 PC 上 |
| 对话在哪里分析 | 云端 | 你 PC 上的 Ollama |
| 价格 | 订阅制 | 0，用你自己的硬件 |
| 静音 | 在应用里 | 核心在把音频写入磁盘之前就丢弃 |
| 知识去哪里 | 他们的应用 | Obsidian + SQLite + 面向任何智能体的 MCP |
| 其他硬件 | — | 可以用你已有的 Omi 吊坠 |
| 识别质量 | 未说明 | whisper `large-v3`，**WER 未测量** |
| 成熟度 | 一个产品 | 一位作者的工作原型 |

Omi 更成熟，有成千上万人在戴。UZEL 的优势是录音留在家里。

## 目录结构

```
core/uzel/           core: ingest → VAD → segmentation → STT → NLU → storage → export
  stt/  nlu.py       transcription and analysis, backend router with a fuse
  worker.py          the two pipeline passes
  quality.py         filter B1–B8
  i18n.py locales/   localisation: catalogues ru.json, en.json
  ui/  desktop.py    page, window, tray
  omi/               Omi app webhooks
bridge/uzel_bridge/  BLE bridge on the PC (bleak): Omi protocol, pairing, DFU
bridge/android/      Android client: :core (pure Kotlin) + :app (BLE, service, UI)
firmware/            pendant firmware (Zephyr / nRF Connect SDK 2.7)
hardware/case-v2/    case: 3MF build scripts, original Omi Triangle v1 models
integrations/mcp/    MCP server, stdio, no third-party dependencies
tests/               pytest; no network needed
tools/               helper tools (public repository export)
```

数据（数据库、音频、`.env`）保存在**仓库之外**，放在 `UZEL_DATA_DIR`。

## 文档

- [宣言](MANIFESTO.en.md)
- [从零安装](docs/en/07-install.md)
- [制作吊坠](docs/en/09-build-the-pendant.md)
- [Android 客户端](bridge/android/README.en.md) · [固件](firmware/README.en.md)
- 目前只有俄语：[与吊坠的第一天](docs/08-первый-боевой-день.md)、
  [概念](docs/zh/00-概念.md)、[架构](docs/zh/01-架构.md)、
  [路线图](docs/zh/02-路线图.md)、[风险](docs/03-риски-и-решения.md)、
  [Omi 拆解](docs/04-разбор-omi.md)、
  [与 Omi 应用的兼容性](docs/06-совместимость-с-приложением-omi.md)

## 许可证

MIT — [LICENSE](LICENSE)。第三方组件（Omi 固件、Opus、电池驱动、Silero VAD、Omi Triangle v1 外壳）
及其许可证列在 [NOTICE](NOTICE) 里。
