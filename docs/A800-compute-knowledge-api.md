# M-14 算力知识

算力知识维护规则解释、原部署恢复手册和故障处理说明，入口为 `/compute/knowledge`。只读取随构建发布的 `compute/knowledge-v1.json`，不连接医疗知识搜索、向量服务或实时业务表，没有上传或写入接口。

## 查询与权限

所有接口要求 JWT，声明 `KNOWLEDGE_QUERY`，ADMIN、EDITOR、REVIEWER、VIEWER 均可读；匿名返回 401。

| 接口 | 参数与用途 |
|---|---|
| `GET /api/compute/knowledge` | `q` 可选，最多 200 字符，按文字、编号与标签检索；`category` 可选：RULE、RECOVERY、TROUBLESHOOTING、BOUNDARY |
| `GET /api/compute/knowledge/{id}` | 固定文档编号，例如 R-15、recovery-runbook、failure-runbook、knowledge-boundary |

返回通用 `Result` 包装。目录包含 `version`、`scope=COMPUTE_DOCUMENTATION_ONLY`、`applicability`、`excludedData`、`articles` 和 `authorizesExecution=false`。每篇文档附 `id/title/category/documentVersion/policyVersion/updatedAt/owner/tags/sources/sections`；每个出处含标题、版本和定位说明。全文以普通文本显示，不执行文档或检索词中的 HTML、脚本或指令。

初始目录共 17 篇：14 条有效规则说明（R-09 已废止）、恢复手册、故障处理、知识边界。规则说明来自已核对的 M-02 对照表和检查实现；恢复及故障手册同时说明当前模拟能力与待完成的实机/完整异常补偿边界。原始需求仍保留在本地“算力资源”，不随本次提交复制。

2026-12-10 更新为 `a800-knowledge-v2`，篇目仍为 17 篇：R-13 增加“可抢占的训练规格”（B 组两卡、A 组三卡或四卡，单卡和其他卡组不抢占）；恢复手册增加“接续后的责任”（接力后原流程只保留历史，不重复恢复）；故障处理增加“观测上报被拒或重复”（N-16/V19 原因码与重试标识）和“容器归属核实与重建”（V18 固定修订、前驱绑定、未确认归属不进入账本）；知识边界同步更新目录版本说明。各篇 `documentVersion` 升到 1.1.0，`updatedAt` 为 2026-12-10。

## 助手引用

`POST /api/compute/assistant/ask` 对 `R-15 规则说明`、`恢复手册`、`故障处理` 等问题确定性路由到 `KNOWLEDGE`。回答逐段引用文档，每条 `citations` 附文档编号、文档版本、适用版本及出处，结构化事实保留命中文档。最多展开四篇，并返回总命中数。无匹配时明确说明，不让模型补写知识或实时事实。

这条路径不调用模型，不触发停止、取消、恢复或规则激活。当前申请和流程仍通过原有权限入口查询。

## 版本和收录边界

`documentVersion` 表示说明文档修订；`policyVersion=A800-v0.7` 表示适用业务基线。两者均不是当前生效的执行规则版本。解释历史决策必须查看追溯中的固定规则集合、规则版本和封存证据；当前账本不能替代历史证据。

修改知识内容时更新该篇文档版本、日期、出处与适用范围，经代码评审后随应用发布。不提供自动吸收提问、日志或回执的功能。

医疗知识、账号操作日志、个人明细、凭据、启动命令、原始动作回执及实时资源事实不进入通用知识目录。需要运行明细时使用已有受权限控制的资源、流程、治理和追溯页面。

## 验证

`ComputeKnowledgeTest` 检查规则覆盖、出处与版本、分类、输入边界、字面检索和知识/实时状态路由。`ComputeKnowledgeHttpTest` 使用本机随机隔离库验证四种角色、匿名 401、无写入口、医疗隔离及带出处的助手回答。页面证据和全量回归结果见 [验收记录](A800-compute-acceptance.md)。本功能没有新增数据库迁移。
