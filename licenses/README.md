# 许可证与归属

- `Apache-2.0.txt` — PocketMoE 项目代码的许可证全文（与根目录 `LICENSE` 相同）。
- `llama.cpp-MIT.txt` — llama.cpp 的 MIT 许可证原文（CPU 源码固定 commit `5f5071831712a1c0b640eaba4223707a25300aec`；可选 Snapdragon b13604 预编译资产对应 commit `eab7ba7ffcc21ecc0ec05004cf14c7ebdfc3cb2d`，Qualcomm 组件条款需另行核对）。
- `onnxruntime-MIT.txt` — 随固定 sherpa-onnx v2.0.4 AAR 打包的 ONNX Runtime 所使用 MIT 许可证原文。
- `eSpeak-NG-NOTICE.md` — 上游 ZipVoice 模型包内可选的 eSpeak NG 数据说明；仓库和 APK 不包含该数据。
- `EPL-1.0.txt` — JUnit 4.13.2 使用的 Eclipse Public License 1.0 原文（仅测试依赖）。
- `BSD-3-Clause-Hamcrest.txt` — Hamcrest Core 1.3 使用的 BSD 3-Clause 许可证原文（JUnit 的测试传递依赖）。

其他第三方组件（AndroidX、Kotlin、kotlinx.coroutines、Gradle、Android Gradle Plugin 等）
均为 Apache-2.0，详见根目录 `THIRD_PARTY_NOTICES.md`。Snapdragon 预编译资产中可能包含的
Qualcomm 组件不以 llama.cpp 的 MIT 许可证自动获得再分发授权，发布 NPU APK 前必须完成
`docs/npu-snapdragon.md` 第 5 节的核查。模型权重的许可证由模型原发布方规定，仓库不包含模型。

