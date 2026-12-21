# Email 双前端声明样板

此包演示一个领域接两个不同前端及不同功能子集，带可运行的 SQLite 搜索后端。这里的 `classic_mail`／`conversation_panel` 是声明样板，尚未绑定已验收 APK，不能作为两个真实 GUI 的运行证明。它不计入已发布 benchmark 阵容。

独立的 [Email Android 实现](../../email/) 提供 Room 领域、GUI、AppFunctions、授权附件与本地 MIME 发送的源码，可在本地构建 APK。`com.dynamicworld.email` 的应用身份、接口契约和发布范围独立于本样板。邮件仅在本地投递。

[bundle.json](bundle.json)关联 [domain](domain.json)、[bindings](bindings.json)、[world](world.json)与两个 frontend。office.email@0.2.0 统一草稿、附件导入、发送及回执契约；Email App 身份与前端身份各自声明版本。

- [classic_mail](frontends/classic.json)：草稿列表 → 独立编辑页 → 工具栏发送；GUI 声明保存、附件导入、发送。
- [conversation_panel](frontends/conversation.json)：会话首页包含底部编辑面板，菜单中发送，可关闭面板；GUI 声明保存和发送，沿用已有附件。

两者的布局、route、控件与 action ID、文案和 pending 展示不同；共同的 save_draft／send_draft 使用相同命令和输入输出。发送等待期间是否锁界面是前端策略；业务去重、版本检查与 operation ID 稳定性属于领域约束。

domain 有 4 个公开 command、4 个公开只读 query、4 个 evaluator_only command；工具层声明 8 个公开能力。World 通过私有 incoming 命令修改领域并引用公开来信观察。附件 schema 描述 artifact 版本、文件名、MIME、大小和 hash，真实 bytes 与授权导入需要实现。

```bash
# 从仓库根目录运行
uv run --extra app-bundles python scripts/checks/validate_app_bundle.py apps/bundles/email-demo/bundle.json --json
```

校验器检查身份、引用、覆盖、副作用、只读恢复与公私隔离，从 canonical schema 生成工具声明 inventory。只报告 contract_and_reference_checks，不验证实际数据、页面渲染、业务权限、handler 或通知唤醒。

实现顺序：持久草稿／文件库 → GUI 与工具共用 domain → 受控投递／回执 → World 来信与公开通知 → Agent watch 恢复 → canonical 评分 → 第二前端行为对照。真实 Gmail／SMTP adapter 另做上游字段、权限和未知投递恢复映射。

任务需要 GUI 附件导入时只选择 classic_mail；同能力的前端对照任务可预置同一附件后保存与发送。这样测试前端变化时不会把缺失功能算成模型失败。

[契约入口](../../contracts/bundles/README.md) · [App 接入指南](../../../docs/guide/integration.md) · [前端声明](frontends/)

搜索已实现，见[运行入口](../../../scripts/demos/email_search_demo.py)和[搜索实现](../../../src/osnativeworld/email_search.py)。运行 `python scripts/demos/email_search_demo.py --help` 查看 seed、put、search 和服务选项。搜索框 binding 仍为 planned；工具声明需要另接真实 provider。
