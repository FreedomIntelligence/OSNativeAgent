# App bundle 接入契约

这是可运行的声明准入基础。schema_version=1，覆盖 bundle、domain、bindings、world 与 interaction；业务实现、真实 GUI 和发布接口仍需接入。它与已有 app_reality_contract 格式独立，不改变冻结阵容。

领域统一实体与行为协议；前端分别声明功能组合、页面、导航、控件和 presentation。视觉 token、组件框架和控件形式由前端选择。同义操作绑定相同 command，能力子集可以不同。

- [bundle](bundle.schema.json)：版本身份及本地文件引用。
- [domain](domain.schema.json)：公开／评测专用操作、输入输出、副作用、恢复及观察引用。
- [bindings](bindings.schema.json)：输入／反馈／局部状态引用，公开 command 或 query 的工具绑定。
- [world](world.schema.json)：私有生命周期、事件命令与公开观察引用。
- [interaction](interaction.schema.json)：各 frontend 的身份、页面、动作、控件、覆盖与展示元数据。

在仓库根目录运行：

```bash
uv run --extra app-bundles python scripts/checks/validate_app_bundle.py apps/bundles/email-demo/bundle.json
uv run --extra app-bundles python scripts/checks/validate_app_bundle.py apps/bundles/email-demo/bundle.json --json
uv run --extra app-bundles python -m pytest tests/test_app_bundle.py -q
```

也可在已有 Python 环境安装 `pip install -e '.[app-bundles]'`，再运行同一脚本。pytest 是开发依赖。单纯校验不需要 Android、模型或外部服务，也不会执行 handler 或下载 schema。

文件引用相对 bundle.json 所在目录，不能逃逸。输入输出使用 JSON Schema 2020-12；本地空片段／JSON Pointer 可用，named anchors、nested resource ID、远程引用与其他 dialect 暂不支持。domain.queries 明确只读；可能保存状态的查询登记为 command。工具绑定必须恰好使用 command_ref／query_ref 其中一个，参数与结果直接投影自 canonical domain。公开输入／GUI／工具不能绑定 evaluator_only；World 管理命令必须 evaluator_only。引用正确不替代真实鉴权或输入映射实现。

结果中的 inventory 是接入声明：包含工具的 canonical schema、副作用、公开性，以及各 frontend 的 screen／control／action 覆盖。仅当 valid=true 才可消费 inventory；失败报告可能含部分声明。工具投影标注 transport_neutral_declaration 与 runtime_binding_verified=false，不是已运行的 MCP／AppFunctions 服务。

当前 equivalence 仅允许 none／planned。schema 校验、引用检查、实际传输绑定、设备行为验收分别报告；runtime_verified=false，证据路径不能直接把行为变成 verified。后续需要实际 APK 身份、能力发现快照、handler 检查与可重复行为证据。

示例见 [Email bundle](../../bundles/email-demo/README.md)及其[两个前端声明](../../bundles/email-demo/frontends/)。App 注册、公开能力与构建见 [App 接入指南](../../../docs/guide/integration.md)。

纯读 GUI 动作可用 query_ref 与 query 输入 binding 直接绑定同一 domain.queries，工具也可绑定同一 query；无需复制一个同义只读 command。具有持久化副作用的查询仍走 command_ref。

当前 v1 接入形态面向具有 GUI 和 World 生命周期的模拟 App，要求至少一个 frontend。纯 WSL 工具后续用 tool-only profile 接入同一领域／工具协议；不需要虚构手机 GUI。当前 CLI 从源码仓库加载 schema，独立 wheel 发布还需要携带 schema 数据。整份校验报告供开发者使用，包含评测专用声明；模型只消费已通过验证的公开 tools 投影。
