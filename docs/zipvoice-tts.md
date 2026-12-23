# ZipVoice 本地语音合成

> 状态：实验性适配。PocketMoE 使用 `sherpa-onnx 2.0.4` 的 Android AAR 加载
> `ZipVoice-Distill FP32`；当前推理后端固定为 **ONNX Runtime CPU**，还不是 Hexagon
> NPU 加速。真机耗时、内存峰值和稳定性以 `docs/testing.md` 与测试报告为准。

## 1. 能力与边界

ZipVoice 是 zero-shot 文本转语音模型：合成一段文字时，需要同时提供一段参考音频以及这段
参考音频对应的原文，模型才会生成音色相近的语音。它和 GGUF 文本模型是两条独立链路：

当前适配包含两个入口：

- **对话页**：Qwen 生成完文字回复后，默认自动释放 Qwen 会话、加载 ZipVoice，把该回复播放为
  语音；每条 AI 回复下方都有「朗读」按钮可单条重播。也可以在对话页关闭自动语音，只保留手动
  朗读。朗读前会清理 Markdown、用自然短句替代代码块，并按长度限制截断，屏幕文字保持原样。
- **声音设置**：从对话页右上角语音图标或语音卡进入的二级页，用于导入模型、管理参考音色、
  测试文本、调整语速/步数、导出 WAV，以及查看 RTF；它不占用底部导航。

| 能力 | 运行库 | 默认后端 | 说明 |
|---|---|---|---|
| Qwen 文本对话 | PocketMoE JNI + llama.cpp | `Hexagon NPU → OpenCL → CPU` | 加载失败时按设置自动回退 |
| ZipVoice 语音合成 | sherpa-onnx + ONNX Runtime | **CPU** | 不复用 llama.cpp 的 Hexagon/OpenCL 后端 |

“默认优先 NPU”仍适用于文本对话。ZipVoice 目前没有可用的 Hexagon HTP0 provider，因此声音设置页
不会伪造 NPU 状态，也不会因为 NPU 不可用而跳过语音生成。将来若接入 QNN、LiteRT 或其他 NPU
运行时，需要单独验证算子覆盖、音频质量和 12GB 内存预算。

## 2. 固定上游文件

脚本固定并校验以下文件；摘要不一致时拒绝安装：

| 文件 | 大小 | SHA-256 | 用途 |
|---|---:|---|---|
| `sherpa-onnx-zipvoice-distill-fp32-zh-en-emilia.tar.bz2` | 477,800,463 bytes | `3b6729d03bf4ba64deeec113048bdbbe55dbc30580b609be76342e0099fd23a8` | ZipVoice encoder、decoder、词典与参考音频 |
| `vocos_24khz.onnx` | 54,157,409 bytes | `bcb3b970e384161c4d634f0bb9e999ff1c471b34c9bc0b1049a5014065ed3cc0` | 24 kHz vocoder |

两项下载合计约 **532 MB**；解压后的目录、手机上的原始文件和由应用导入的私有副本会分别占用
空间。建议准备 **至少 2 GB** 可用存储，并在手机上保留导入完成后的外部副本或删除它们前先确认
应用内模型可正常加载。模型不在仓库和 APK 中，`.gitignore` 会排除模型、归档和参考 WAV。

## 3. 下载并准备可导入目录

### 3.0 应用内在线下载（推荐）

打开应用 →「模型」→「在线模型」底部「ZipVoice-Distill FP32（中/英）」卡 →「下载声音模型」。
应用会依次下载第 2 节的两个固定文件（共约 507 MB），在下载过程中流式校验 SHA-256 与固定大小，
然后用 `commons-compress` 安全解压（拒绝路径穿越、链接与特殊文件，限制条目数与解压体积），
放入 `vocos_24khz.onnx` 并通过 `ZipVoiceFiles.inspect` 校验后自动登记为当前声音模型。导入成功后
压缩包与 vocoder 的下载副本会自动删除。

下载支持 HTTP Range 断点续传、取消/失败保留分片与重试；「模型」页的镜像开关同时作用于
Hugging Face 与 GitHub 链接（分别为 `hf-mirror.com` 与 `gh-proxy.com`，失败回退原域名）。
开始前要求至少「文件大小 + 1 GB」可用存储。

### 3.1 推荐方式：在本机运行脚本

要求 Python 3.8+。Windows 入口：

```powershell
.\scripts\fetch-zipvoice-model.ps1
```

或在任意平台调用 Python：

```powershell
python scripts/fetch-zipvoice-model.py
```

默认结果：

```text
models/zipvoice-distill-fp32-zh-en-emilia/
├─ decoder.onnx
├─ encoder.onnx
├─ vocos_24khz.onnx
├─ tokens.txt
├─ lexicon.txt
├─ espeak-ng-data/
├─ test_wavs/
│  ├─ news-female.wav
│  ├─ prompt.txt
│  └─ ...
├─ .pocketmoe-zipvoice.json
└─ SHA256SUMS
```

脚本默认直接访问固定 GitHub Release URL。网络较慢或直连中断时，可以显式选择一个你信任的镜像
前缀；脚本仍会校验上述固定大小和 SHA-256：

```powershell
python scripts/fetch-zipvoice-model.py `
    --mirror-prefix https://gh-proxy.com/
```

支持选项：

- `--dest <目录>`：输出到其他位置；
- `--cache-dir <目录>`：修改下载缓存；
- `--model-archive <tar.bz2>` / `--vocoder <onnx>`：使用已下载文件；
- `--retries <次数>`：调整断点续传重试次数；
- `--force`：重新解压并原子替换已存在的目标目录；
- `--help`：查看完整说明。

脚本先下载到缓存中的 `.part` 文件，支持 HTTP Range 续传；只有大小与 SHA-256 全部匹配后才会
解包。解包路径会检查顶层目录、路径穿越、链接与大小上限，并在目标父目录中完成 staging 后原子
替换。不要手动跳过校验，也不要用改过文件名的旧模型绕过导入检查。

### 3.2 手动方式

如果不使用脚本，请从 `k2-fsa/sherpa-onnx` 官方 Release 获取固定 `tts-models` 模型包和
`vocoder-models/vocos_24khz.onnx`，按第 2 节目录结构解包，并把 `vocos_24khz.onnx` 放到模型
根目录。随后至少自行核对第 2 节 SHA-256。缺少模型包内 `test_wavs/news-female.wav` 或
`test_wavs/prompt.txt` 时仍可在应用内另行导入参考 WAV 并填写原文；但脚本输出会保证这些示例
文件齐全，便于首次使用。

## 4. 导入手机

### 4.1 常规 SAF 流程

1. 把整个 `zipvoice-distill-fp32-zh-en-emilia` 文件夹复制到手机的 `Download` 等普通目录，
   不要只复制三个 ONNX 文件而丢掉 `test_wavs` 或 `lexicon.txt`；
2. 确认手机剩余空间至少能再容纳一份模型目录；
3. 打开 PocketMoE →「对话」→ 右上角语音图标（或「AI 语音回复」卡）→「声音设置」→
   「导入模型文件夹」；
4. 在系统目录选择器中选中第 1 步的完整文件夹并授权；
5. 保持页面在前台，等待文件复制与校验完成；应用会把目录复制到
   `filesDir/tts/models/<model-id>/`，之后无需保留外部副本。

应用不申请外部存储权限。系统文件选择器授予的目录访问量通过 SAF 使用；模型文件不会贴到 APK
assets，也不会被扫描到其他目录。

### 4.2 ADB 准备文件

可先把脚本生成的目录推到手机下载目录：

```powershell
adb push .\models\zipvoice-distill-fp32-zh-en-emilia `
    /sdcard/Download/zipvoice-distill-fp32-zh-en-emilia
```

然后按 4.1 在应用内选择该目录。调试构建若只是做自动化真机测试，可在应用启动并执行过一次模型
初始化后，用 `run-as` 把测试目录放入应用私有测试路径；该路径只用于开发和仪器测试，不会替代
面向用户的 SAF 导入流程。

## 5. 参考资料与合成

### 5.1 参考 WAV 约束

应用在写入前解析 RIFF/WAVE，不调用会直接终止进程的不安全 WAV reader。参考音频必须满足：

- 单声道、16-bit PCM；
- 采样率为 8 kHz–96 kHz；
- 文件不超过 32 MB，时长不超过 60 秒；
- 文件非空、所有 RIFF 分块长度有效。

官方 `test_wavs/news-female.wav` 会优先作为默认参考音，原文从同一目录的 `prompt.txt` 自动
填入。也可以从系统文件选择器导入自定义 WAV，并手动修改参考原文。**原文必须与参考音频实际说
的内容一致**；只换文本、不换对应音频会使结果质量下降或出现不可预测的时长。

### 5.2 声音设置工作流

1. 导入并选中一个可用模型，确认 encoder、decoder、vocoder、tokens 和 lexicon 状态为就绪；
2. 确认参考音频与参考文本；
3. 输入待合成文本；
4. 调整语速（0.7–1.3，默认 1.0）和采样步数（2–16，默认 4）；
5. 点「生成并播放」。应用在后台线程加载模型、串行执行一次合成，完成后再播放音频；
6. 可点「停止」中止正在进行的合成或播放，也可将生成结果导出为标准单声道 16-bit WAV；
7. 「填入最近一条 AI 回复」只会复制当前会话文本，不会自动联网或调用云端语音服务。

页面显示模型加载耗时、合成耗时、音频时长、采样率和 RTF。RTF 的定义是
`合成耗时 ÷ 音频时长`，小于 1 表示合成速度快于实时；首轮网络（模型加载）耗时不计入 RTF。

### 5.3 对话中的语音回复

1. 先在对话页进入「声音设置」，完成模型、参考音频和参考文本配置；对话页语音卡会显示 ZipVoice 是否就绪；
2. 默认勾选「AI 回复生成后自动播放语音」。关闭后，生成文字不会自动发声，但仍可点回复下的「朗读」；
3. Qwen 完成文字生成后，应用依次关闭 llama session、等待 native 内存释放、加载 ZipVoice、
   合成并播放。状态栏会显示当前阶段、合成耗时和 RTF；
4. 播放中发送新消息会先停止语音任务并释放 ZipVoice，再加载 Qwen 生成下一轮文字；
5. 点输入区上方的「停止」可中止正在进行的语音合成或播放。离开对话页也会立即停止并释放。

这种串行切换会牺牲一次文本模型重载时间，但避免了 12 GB 手机同时常驻 4B 文本模型与 FP32
语音模型造成的内存压力。若自动语音开关开启但尚未完成 ZipVoice 配置，文字回复仍会正常完成，
状态条会提示「语音未启用」。

### 5.4 内存与生命周期

- ZipVoice FP32 与 4B 文本模型同时常驻可能触发 MIUI 内存回收；对话语音路径会在加载 ZipVoice
  前先关闭并等待 llama session 释放，新消息到达时则反向释放 ZipVoice。离开页面会停止播放并
  释放对应 engine。
- 合成与释放由同一个互斥锁串行执行，避免 `OfflineTts` 并发调用；停止请求通过回调返回 0
  传递，生成的空结果不会播放。
- 不保证所有 8GB 设备都能在 FP32 下稳定运行。若出现进程被系统回收或 native OOM，应先结束
  其他应用、缩短参考音频与待合成文本，再评估量化模型；不要把量化文件名受支持等同于每个
  上游量化包都经过真机验证。

## 6. 隐私与权限

「声音设置」页不需要 `RECORD_AUDIO` 权限：

- 模型与参考音频都通过 SAF 选择，复制到应用私有目录；
- 音频由 `AudioTrack` 本地播放，导出由用户主动选择目标位置；
- 文本、参考音频和生成音频不上传，不写入任何网络服务质量数据；
- 应用 Manifest 只声明 `INTERNET`，用于用户主动下载模型；声音模型可直接在「模型 → 在线模型」中下载，
  默认访问 `github.com`，镜像开关开启时先访问 `gh-proxy.com`。合成与播放本身不联网。

## 7. 常见问题

| 现象 | 原因 | 处理 |
|---|---|---|
| 导入提示 `encoder.onnx`、`decoder.onnx` 或 `vocos_24khz.onnx` 缺失 | 只选了单个文件、解包不完整，或 vocoder 未放进模型根目录 | 重新选择包含完整目录结构的文件夹，或重跑脚本 |
| 导入提示 `tokens.txt` / `lexicon.txt` 缺失 | 模型目录被精简或用错模型包 | 使用第 2 节固定资产 |
| 提示需要单声道 16-bit PCM | 参考音频是多声道、浮点、24-bit 或容器格式不对 | 先转换为 mono PCM Signed 16-bit WAV |
| 合成很慢或中途停止 | CPU/ONNX Runtime；12GB 内存压力；长文本或长参考音频 | 缩短输入，关闭其他大模型/应用，保持前台后再试 |
| 没有声音 | 合成被停止、系统媒体音量为 0，或未成功生成 | 查看状态与 RTF，重新生成；确认设备媒体输出 |
| 模型加载失败 | ONNX、vocoder、词典缺失，或设备内存不足 | 重新验证目录，检查 logcat；必要时重启应用后再试 |
| 想用手机 NPU | 当前 sherpa-onnx ZipVoice 路径没有 Hexagon provider | 本版本仅承诺 CPU；不要把文本模型的 NPU 成功误认为 TTS 也走 NPU |

## 8. 许可证与再分发

- ZipVoice 上游项目：Apache-2.0，<https://github.com/k2-fsa/ZipVoice>；
- sherpa-onnx：Apache-2.0，固定 Android AAR `v2.0.4`，构建前由
  `scripts/fetch-sherpa-onnx.py` 获取，不提交进仓库；
- ONNX Runtime：MIT，许可证全文见 `licenses/onnxruntime-MIT.txt`；
- 模型权重、参考音频与上游模型包中的 eSpeak NG 数据不从 PocketMoE 的 Apache-2.0 获得授权。
  模型包可能包含 `espeak-ng-data/`；公开再分发该目录或重新打包模型前，必须另行核对 eSpeak NG
  及各语言数据的条款，详见 `licenses/eSpeak-NG-NOTICE.md`。

仓库不保存模型权重。公开发布 APK 时只包含固定 AAR 中的运行库；是否允许公开再分发某个
预编译 AAR/模型目录，仍应以对应上游 Release 与第三方条款为准。
