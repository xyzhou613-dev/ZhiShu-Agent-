# M-09 / M-10 / M-11：算力数据治理、申请追溯与流程告警

本文记录 V17 三项治理能力的接口、写入边界和页面入口。三项能力都只读既有业务事实，不新增第二套账本：

- M-09 数据治理：把不合格观测、来源冲突、缺失恢复配置登记为可追溯问题，重新采集并核对后才能关闭。
- M-10 申请追溯：一单串起申请、作业、正式决策、逐条规则结果、当时证据、流程动作、事件、预留与持有。
- M-11 流程告警：把动作失败/未知、通知失败、步骤阻塞和恢复等待落成站内告警；已读只代表维护人员看过。

业务库 V17 新增 `compute_quality_issue`、`compute_alert` 两张表，业务表总数为 48。平台库不变，仍为 V9。

> 共享业务库上另有一个来自并行分支的 V16（B 组收尾交接，仅给 `workflow_run` 增加 `continuation_of_workflow_id`）。本分支没有该迁移文件，因此算力业务库启动 Flyway 时忽略“已应用但本地缺失”的迁移，其余校验和或失败状态仍按默认报错；本分支的治理迁移编号为 V17。

## 接口与权限

沿用登录、Bearer Token、`Result` 和 `PageResult`。业务错误为 HTTP 200、`code=500`；匿名 401；角色不允许 403。

| 接口 | 权限 | 行为 |
|---|---|---|
| POST /api/compute/governance/scan | ADMIN / EDITOR | 请求 `nodeKey`、`requestId`；采集并封存证据快照，登记或更新质量问题 |
| GET /api/compute/governance/issues | 四种角色 | 分页查询问题，未关闭优先，按最近发现倒序 |
| POST /api/compute/governance/issues/{id}/verify | ADMIN / EDITOR | 用该问题所属节点与申请重新采集并核对；只有最新事实不再包含该问题时才关闭 |
| GET /api/compute/trace/requests/{id} | 四种角色 | 按申请返回完整证据链（11 段） |
| GET /api/compute/alerts | 四种角色 | 分页查询告警，未解除、未读优先 |
| GET /api/compute/alerts/unread-count | 四种角色 | 未读且未解除的告警数，用于顶栏角标 |
| POST /api/compute/alerts/refresh | ADMIN / EDITOR | 按受管流程与执行动作重新核对并增删告警 |
| POST /api/compute/alerts/{id}/read | ADMIN / EDITOR | 标记已读；不改动作、流程、分配或恢复状态 |

```json
// POST /api/compute/governance/scan
{"nodeKey":"a800-demo","requestId":3}

// 返回
{"snapshotId":9,"issuesFound":5,"authorizesExecution":false}
```

`scan` 在业务事务里先锁节点行，再采集快照、更新问题、追加 `COMPUTE_GOVERNANCE` 事件；任一步失败整体回滚，不会留下半份快照或半份问题。问题按 `(node_id, subject_key, reason_code)` 去重：重复出现只累加 `occurrences`、刷新最近快照和来源，不新开一条。同一节点上一轮未再出现的旧问题会被标记 `present=false`，但仍保持 `OPEN`，等待核实。

## 检查项与问题归属

`scan` 复用了 N-03 服务端证据采集，因此下列检查与正式决策看到的证据完全一致：

| 原因码 | 含义 |
|---|---|
| `MISSING_GPU_INVENTORY` / `MISSING_OBSERVATION` | 节点没有卡清单，或某张卡/节点水位没有观测 |
| `INVALID_VALUE:*` | 必填字段类型、取值非法，例如布尔字段不是布尔、水位为负 |
| `VALUE_OUT_OF_RANGE:*` | 节点内存/临时/持久使用量超过登记容量 |
| `SUBJECT_MISMATCH` | GPU UUID 与节点卡清单对不上 |
| `SOURCE_MISMATCH` / `SOURCE_NOT_CONNECTED` | 观测来源不是生效集合登记的权威来源，或来源类型不可信 |
| `OBSERVATION_ERROR` | 最新观测状态不是 `OK`，不补零、不沿用旧值 |
| `STALE_EVIDENCE` | 观测超过规则与数据资产登记的最大年龄 |
| `SOURCE_CONFLICT` | 同一对象的最新有效观测来自多个来源且关键字段不一致 |
| `RESTORE_CONFIG_MISSING` | 可抢占部署的实际持有修订没有恢复配置，交接后无法恢复 |

问题的 `asset_code`、`owner`、`source` 取自生效规则集合中的数据资产登记，因此页面能直接回答“谁负责、以谁为准”。数值越界和多来源冲突先写入快照 `manifest.issues`，`manifest.usable=false`，该快照不能作为准入证据。

`verify` 只按该问题的节点和申请重新采集一次，不采信页面上的旧值，也不接受调用方传入的观测时间。最新证据仍包含该问题时就返回 `resolved=false` 和明确原因；关闭问题只改治理记录，不释放预留、持有或队列。

治理事件写入 `resource_event` 后由数据库触发器保护：`COMPUTE_GOVERNANCE` 与 `COMPUTE_ALERT` 来源的事件不允许更新或删除。

## 申请追溯

`GET /api/compute/trace/requests/{id}` 返回以下记录。缺数据时为 `null` 或空数组。

| 字段 | 内容 |
|---|---|
| `request` | 申请编号、员工、项目、任务类型、申请卡数、状态、提交时间 |
| `jobs` | 作业历史、有效卡数、起止时间 |
| `decisions` | 正式决策的种类、结论、原因、判断时点、规则集合、快照、是否当前 |
| `checks` | 逐条规则结果、规则编码与版本、定义版本、执行器版本、原因码 |
| `evidenceLinks` | 规则检查与证据的对应关系 |
| `snapshots` | 封存快照的判断时点、规则集合与清单 |
| `evidence` | 当时 GPU、节点、队列取值及采集/有效期 |
| `workflows` | 流程步骤、目标、恢复责任、原部署/持有、结束原因 |
| `actions` | 动作编号、类型、步骤、状态、尝试与核对次数、错误码 |
| `recoveries` | 原部署、卡组、固定修订、实际持有及五个恢复阶段的结果与时间 |
| `manualRetries` | 人工重试的动作、操作编号、发送次数、处理人、原因、时间和结果 |
| `events` | 资源事件历史 |
| `allocations` / `holds` | 预留与实际持有、持有区间与恢复版本 |

查询使用显式列清单，`manualRetries` 提供人工处理对应的原操作编号。启动命令、通知对象、领取令牌和原始回执仅在受管接口按权限访问。追溯只读取 `sealed=TRUE` 的快照。响应固定带 `authorizesExecution=false`、`ledgerReplay=false`，提醒页面：当前账本不等于历史回放。

## 流程告警

`refresh` 遍历受管流程，重新核对：

| 来源 | 原因码 |
|---|---|
| 执行动作 `FAILED` / `UNKNOWN` | `ACTION_FAILED` / `ACTION_UNKNOWN` |
| 通知动作失败或未知 | `NOTIFICATION_FAILED` / `NOTIFICATION_UNKNOWN` |
| 流程步骤存在 `last_error` | `WORKFLOW_STEP_BLOCKED` |
| 恢复步骤等待资源或发送前复核不通过 | `RECOVERY_WAITING` |

列表提供 `action_id`、`action_step`、`action_status`、`action_error_code`、`operation_key`、`last_error` 和 `next_run_at`。由 `allowed_operation` 区分当前处置。

| 值 | 处置 |
|---|---|
| `WAIT_REEVALUATION` | 等待资源，查看原因和下次检查时间，现有调度器继续重评 |
| `RECONCILE` | 回执未知，ADMIN 或 EDITOR 按原操作编号核对结果 |
| `RETRY` | 当前步骤动作已确认失败且允许安全重试，ADMIN 填写原因后处理 |
| `NONE` | 已解除或当前需要核验流程及原因，页面不提供重试入口 |

告警按 `(workflow_id, alert_key)` 去重，`alert_key` 固定为动作编号、步骤或恢复状态，重复核对只累加次数与最近时间。当最新结果不再出现原问题时，下一次核对会把旧告警置为 `active=false` 并记录 `ALERT_CLEARED`。重复核对仍激活的告警保留已读标记。

`read` 只写 `acknowledged_at/acknowledged_by` 并追加审计事件。它不会把动作从 `UNKNOWN` 改成成功，不会解除持有或预留，也不代表通知渠道已经投递。页面同时展示处置方式和已读状态。点击「查看动作」直达工作台当前动作，点击「追溯申请」可查看人工处理记录。

## 页面

| 路由 | 入口 | 内容 |
|---|---|---|
| `/compute/overview` | 资源总览 | 卡组、成员卡、实际持有、待生效预留、账本空闲、不可直接分配原因；入口按钮进入申请、治理、追溯、告警 |
| `/compute/governance` | 算力数据治理 | 节点与申请编号、检查按钮、问题列表（对象、原因、负责人、来源、次数、快照、状态）与核实按钮 |
| `/compute/trace?requestId=` | 申请追溯 | 申请摘要、原模型恢复和折叠明细 |
| `/compute/alerts` | 流程告警 | 告警核对、可用处置、工作台动作、已读与追溯入口 |

侧边栏只在算力模式显示这组导航；医疗知识库、问数、链路、证据链、场景和本体演化入口在算力模式隐藏；治理、追溯、告警三项只对 ADMIN / EDITOR 展示，VIEWER / REVIEWER 直接访问会被路由守卫送回资源总览，后端仍独立返回 403。

## 验证

- `ComputeReviewDatabaseTest` 5 项：重复问题更新原记录并累计次数、核实需要新的合格事实、来源冲突与数值越界不能成为调度证据、审计写入失败整体回滚、告警已读不解除未知动作且追溯不含敏感字段。
- `ComputeBWorkflowHttpTest` 补充真实 HTTP 角色矩阵：四种角色读取追溯/治理/告警，EDITOR 可检查与刷新，VIEWER / REVIEWER 写操作 403，匿名 401，追溯响应不含启动命令、通知对象、领取令牌与回执。
- 空库迁移断言更新为 48 张业务表；V15→V17 升级与重复迁移检查保留。
