# native/llama — llama.cpp JNI 适配层

这是 `RuntimePort` 在 CPU 上的唯一实现边界：Kotlin 只能通过
`com.pocketmoe.app.nativebridge.LlamaJni` 调用这里，业务层不得直接调用 JNI。

## 目录

```text
native/llama/
├── CMakeLists.txt
├── LLAMA_PIN.json        固定 commit 与源码归档 SHA-256
├── src/pocketmoe_llama.cpp   JNI 薄适配层
└── llama.cpp/            git 子模块（不提交、不修改）
```

## 拉取

```powershell
git submodule update --init --recursive
```

子模块固定在 `LLAMA_PIN.json` 的 commit `5f5071831712a1c0b640eaba4223707a25300aec`；
其源码归档 SHA-256 为 `ec0808f689ba988cd4435d50f91a554a5a604b5cae6a4a2b1ba8a3c936b44c4c`。
升级前必须运行提示词回归与内存测试。

未检出子模块时 CMake 仍会构建一个占位 `libpocketmoe_llama.so`，它只返回
“llama.cpp submodule is not linked”，不会伪装成可用的推理后端。

## 约束

- llama.cpp 是独立组件，适用 MIT 许可证（`licenses/llama.cpp-MIT.txt`），不得就地改源码；
- 模型文件是不可信输入：所有长度在分配前有上限检查；
- JNI 层保持薄：加载/取消/释放与 `RuntimePort` 一一对应，不承载业务逻辑；
- 每次只激活一个主模型；切换前必须 `close()` 上一个会话；
- `nativeCancel` 通过原子标志中断逐 token 循环。

