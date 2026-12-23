# 参与贡献

欢迎提交 Issue 和 Pull Request。本项目采用 Apache License 2.0，贡献即视为同意以该许可证发布。

## 提交 Issue

使用 `.github/ISSUE_TEMPLATE` 下的模板，并至少填写：设备、模型、量化、后端、上下文、诊断摘要。
没有真实设备数据时请写明“未实测”，不要填猜测值。

## 提交 Pull Request

1. 从 `main` 新建分支，一个 PR 只做一件事；
2. 在本地运行 `./gradlew :app:testCpuDebugUnitTest :app:lintCpuDebug`（Windows 用 `gradlew.bat`）；改动 NPU/OpenCL 路径时，先按 `docs/npu-snapdragon.md` 准备预编译库，再运行 `:app:testNpuDebugUnitTest :app:lintNpuDebug`；
3. 描述改动、动机和验证方式，并附上未验证的已知风险；
4. 不提交模型权重、个人配置、签名密钥、本地路径或真实用户数据。

## 代码约定

- 业务层只依赖 `RuntimePort`，不得直接调用 JNI；
- 界面线程禁止执行模型加载、文件哈希和推理；
- 新增依赖须在 `THIRD_PARTY_NOTICES.md` 登记；
- 面向用户的速度数字必须注明模型、量化、上下文、后端、输入长度和温度状态。

