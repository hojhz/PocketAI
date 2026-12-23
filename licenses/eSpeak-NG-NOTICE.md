# eSpeak NG 数据说明

PocketMoE 的源码仓库和 APK 不包含 eSpeak NG 程序或其语音数据。上游
`sherpa-onnx-zipvoice-distill-fp32-zh-en-emilia.tar.bz2` 模型包可能带有
`espeak-ng-data/`；该目录由用户通过下载脚本或原发布方获取，并保留在用户设备上的模型目录。

eSpeak NG 上游项目采用 GNU General Public License v3.0（或更新版本）；其语音数据、
词典和模型包还可能包含各自的语言数据条款。ZipVoice 项目本身的 Apache-2.0 许可证不能
自动覆盖这些数据，PocketMoE 的 Apache-2.0 许可证也不覆盖模型权重或 eSpeak NG 数据。

因此：

- 使用脚本在本机准备模型不等于 PocketMoE 向用户再分发模型数据；
- 公开再分发模型目录、集成安装包或镜像前，应逐项核对模型发布说明、eSpeak NG 和数据来源的
  许可与署名要求；
- 需要更宽松再分发条件时，应联系相关权利人，或改用不含受限语音数据的模型方案。

上游资料：

- <https://github.com/espeak-ng/espeak-ng>
- <https://github.com/k2-fsa/ZipVoice>
- <https://github.com/k2-fsa/sherpa-onnx/releases/tag/tts-models>
