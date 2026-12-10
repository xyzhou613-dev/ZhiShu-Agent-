# A／B 组训练抢占、接续与原部署恢复（模拟）

业务基线为《A800 算力本体评审稿 v0.7》，基础表沿用数据库 v0.2。本次扩展已有 N-11 推进器、N-07 正式预留、N-12 动作和 N-13 持久模拟器，支持 A 组三卡／四卡训练和 B 组单卡／两卡训练抢占各自组内的常驻部署。训练退出后优先让位给合格队首，最终按首次固定的修订恢复部署。单卡优先选择健康空闲的 FLEX。FLEX 被占、已有预留或健康不满足时，单卡重选 B 组。

N-08 原子交接、N-09 让位／恢复／等待资源及 N-14 原部署恢复覆盖 A／B 组模拟。三卡作业在 `allocation_gpu` 中只记录三张使用卡，整组仍由该作业持有。第四张卡随组保留，模型 A 的恢复须校验全部四张卡。B 组单卡只写一条 `allocation_gpu`。常态按本地卡号优先选择满足健康和显存要求的 04，另一张随组保留。恢复模型 B 时两张卡都要满足整组条件。两组使用同一流程和现有业务表。

## 与原文档、样例的差异

- 单卡直通 FLEX 和 B 组抢占都使用 `/api/compute/workflows`。N-07 的 PENDING 表示待生效预留，交接确认后才形成实际持有。
- 样例模型 A 已标记为可抢占，实际持有使用修订 #1。请通过部署 #1 的恢复登记接口显式声明该修订的每卡显存、互联要求和 harness 团队。
- 原 RESTORE 投影因缺少每卡显存、互联需求而返回 `UNKNOWN_RESTORE_GPU_REQUIREMENTS`。现在仅在显式引用新的恢复需求登记时才进行完整检查；没有登记的旧调用仍返回未知。
- 样例模型 B 已配置 `preemptible=true`，实际开放持有指向 `deployment_revision=2`。该修订有内存、临时盘和持久盘需求，但缺少恢复 GPU 需求及 harness 责任。V15 不补造这些历史字段，必须由负责人为未来执行显式登记。登记中的 NONE 表示**没有互联要求**，不表示已探测出组互联能力。NVLINK / PCIE 在当前硬件能力未登记时明确阻断。
- V20 在业务库升级时撤销 V2 创建、尚未执行且没有正式回执或容器归属记录的样例申请 #1 及其预留，保留历史记录和模型 B 的实际持有。B 组可按正常流程接受新的预留。
- V15 在 v0.2 基础表上增加 `deployment_recovery_spec`、`compute_restore_reservation`，并扩展现有 workflow_run；最新业务表数为 46。V16 在流程表增加可为空的前序流程外键，并用唯一键保证每个流程最多产生一个接续流程。历史记录保持原值，业务表数量仍为 46。
- 旧单卡说明曾将“启动失败后保留 APPROVED”描述为可直接 N-01 重试，与源码不符：N-01 仍要求原作业无执行流程记录。因此本次失败训练会先完成退出和恢复，不自动生成后续训练；已有流程的失败作业重试限制保持，原说明已修正。N-12 的管理员安全重试针对原执行动作，两者不能混淆。

## 恢复依据与接口

所有接口需 Bearer Token，沿用 Result：成功 `code=0`，业务拒绝 HTTP 200 / `code=500`，匿名 401，角色拒绝 403。

| 接口 | 权限 | 用途 |
|---|---|---|
| GET /api/compute/deployments | ADMIN / EDITOR | 查看部署、可抢占标记、原卡组、实际持有修订、当前配置修订、最新恢复需求登记 |
| POST /api/compute/deployments/{id}/recovery-specs | ADMIN / EDITOR | 为该部署已有修订追加未来恢复需求与 harness 责任 |

登记体示例（仅为隔离演示，实际数值和团队必须经过确认）：

```json
{"revisionId":2,"vramBytesPerGpu":1073741824,"gpuInterconnect":"NONE","harnessTeamId":1,"declaration":"隔离演示中，负责人确认每卡需求为 1 GiB，DEMO 团队承担 harness 责任"}
```

revisionId、vramBytesPerGpu、harnessTeamId 均为正的 long 整数；修订须属于部署，团队须存在。gpuInterconnect 为 NONE / NVLINK / PCIE；declaration 为非空、最多 512 字符的说明。内存和两类磁盘仍读取该修订的字节值。响应 `data` 是新登记记录，沿用数据库字段名，包含 id、revision_id、vram_bytes_per_gpu、gpu_interconnect、harness_team_id、declaration、declared_by、created_at；时间按 UTC 解释。

正式预留和创建流程使用相同的卡数组合。FLEX 支持单卡直通，B 组支持一至两卡训练抢占或接力，A 组支持三至四卡。为占用中的常驻部署做抢占预留时，检查实际持有修订的恢复需求登记。缺登记、互联能力待核对或整组恢复显存不足时返回 WAITING，保留队列顺序，补齐条件后可重新尝试正式预留。

创建流程时，在资源事务中复核 N-07 回执的实际持有、抢占条件和恢复登记，再固定原 hold、修订及登记。通知对象由部署负责人、负责人团队、项目关联团队及显式 harness 团队推导、去重并固定。已有旧回执仍可补齐登记后重试创建。

登记和 deployment_revision 不允许 UPDATE / DELETE；应追加新记录或新修订。流程一旦固定原部署、原 hold、恢复修订、需求登记及通知对象，也不能改写。后续登记、current_revision_id 变化不影响进行中的恢复。恢复成功后的实际持有可能仍指向旧修订，这是如实保留原现场；不擅自把新配置当成已部署。

## 流程与状态

创建、分页、详情、advance、stop、cancel 的路径和权限见 [单卡流程接口](A800-compute-single-card-workflow-api.md)。新分支不新增另一个推进接口或调度器。

| 步骤 | 检查及确认 |
|---|---|
| NOTIFY | 用服务端证据复核 R-13、容量、GPU 适配、健康及 R-11；R-05 放行后通知；R-08 检查送达。失败、未知或未及时确认送达直接撤销训练预留，不摘流 |
| DRAIN | 只有通知确认成功才摘流；失败进入撤销健康检查和接流量补偿 |
| WAIT_INFLIGHT | 读取新 DEPLOYMENT 观测，要求原修订、已摘流、在途请求为零，否则持久等待 |
| STOP | 使用固定 N-12 操作；UNKNOWN / RUNNING 只核对原结果，未确认退出和释放 GPU 不进入交接 |
| HANDOVER | 锁节点、各组、申请、作业、流程，重新核验原 hold、预留指针、原批准规则集合、R-05、健康、容量和证据；原部署退出且目标整组现场空闲后，原 hold 关闭、训练 OCCUPIED、新 hold 和组指针在一个事务提交 |
| START_JOB / RUNNING | 复用已有训练动作与停止请求；重复推进不重复启动 |
| STOP_JOB / RELEASE | 退出确认后才关闭训练 hold、释放分配并归档作业；流程继续，恢复责任保持 OWED |
| RESTORE_CHECK | 按当前生效集合和最新服务端观测重评队列，只尝试重评后的原组队首。合格则在同一事务写正式预留、CLOSURE 决策和接续流程。否则记录原因，再按固定修订执行恢复检查或进入等待资源 |
| CONTINUE_HANDOVER | 接续流程重新确认原部署仍在停服状态、新预留和现场可用，然后把 PENDING 分配转为 OCCUPIED。下一步通过已有动作日志启动训练 |
| RESTORE | 通过后先保留原组及恢复容量；发送前再次核验整组健康、容量与现场。通过 N-12 恢复原修订；未知结果保留预留并只查询原操作；成功后转换为原部署的实际 hold |
| HEALTH_CHECK | 恢复成功后检查健康，失败不能接流量 |
| RESUME_TRAFFIC / RESTORED_NOTICE | 确认接流量后恢复状态为 RESTORED，再向固定对象发送恢复通知；通知未确认时进度保留 |
| DONE | 整条责任处理完成；重复推进不产生新动作或新持有 |

详情增加 original_deployment_id、original_hold_id、restore_revision_id、restore_spec_id、recovery_state、last_closure_decision_id。OWED 为尚待恢复；WAITING 为等待资源；TRANSFERRED 为责任已交给接续流程；RESTORING 为恢复资源已保留；CHECKING 为部署已启动但仍待健康和接流量；RESTORED 表示恢复及接流量已确认；NOT_REQUIRED 表示撤销发生在未改变原部署时。训练结束不等于流程完成。

B 组单卡作业退出后，可把整组让给仍以 B 为目标且通过核验的单卡或两卡队首。单卡队首如果在重评时改去 FLEX，原 B 流程继续判断恢复或等待。交接成功后前一流程结束，接续流程的 `continuation_of_workflow_id` 指向它。接续流程继承同一原部署、卡组、原持有、固定修订、恢复需求及通知对象，直接从 `CONTINUE_HANDOVER` 进入训练。取消未交卡的接续训练会撤销待生效预留并回到收尾。已交卡的接续训练取消或启动失败时，按原动作编号核对和停止，收到退出确认后再回收。最后一个持有恢复责任的流程负责启动原部署，健康检查通过后接回流量。

`last_error` 保留等待或异常原因。资源等待时可手动 `advance` 触发重评，启用已有轮询时也会按 `next_run_at` 重评。CLOSURE 的 HANDOFF / RESTORE / WAIT_RESOURCE 都引用本流程的 SUBMISSION 决策，重评通过 `supersedes_decision_id` 保留前次判断。已有动作继续按本流程的正式预留和提交决策关联。

恢复资源保留按节点计入其他组的容量投影。恢复保留转换为实际持有时在同一事务中完成。恢复责任未清偿期间，外部 N-07 预留仍受 `GROUP_RECOVERY_OWED` 或 `GROUP_RESTORING` 保护。只有持责流程能在节点、卡组、申请和作业锁内为合格队首建立接续预留。

## 查询收尾结果

`GET /api/compute/workflows/{id}` 在已有响应的 `data.closure` 返回最近的收尾摘要。没有收尾决策时该字段省略。以下省略了部分字段。

```json
{
  "id": 12,
  "step": "DONE",
  "recovery_state": "TRANSFERRED",
  "last_closure_decision_id": 34,
  "closure": {
    "id": 34,
    "outcome": "HANDOFF",
    "reason_code": "DEFER_RESTORE",
    "rule_set_id": 2,
    "snapshot_id": 61,
    "previous_decision_id": 29,
    "supersedes_decision_id": null,
    "exit_action_id": 53,
    "projection_run_id": 21,
    "queue_head_request_id": 8,
    "queue_head_reason_code": "PASS",
    "queue_head_projection_run_id": 21,
    "next_request_id": 8,
    "next_workflow_id": 13,
    "next_receipt_id": 9
  }
}
```

- **HANDOFF**：目标仍为原组且是 R-12 队首，R-02、R-03、R-14 与准入、证据和现场检查通过。旧流程收尾决策引用本次接续投影的证据快照，接续流程也有自己的 N-07 正式回执及准入、提交决策。
- **RESTORE**：没有合格的原组队首，且原修订按 R-15、R-03、R-11 和现场检查可恢复。重评后改去其他组或无目标的申请不占原组顺位。仍指向原组的队首如果容量不足，记录 `QUEUE_NO_CAPACITY` 并检查恢复，后面的同组申请不会越过它。
- **WAIT_RESOURCE**：让位和恢复都不具备条件。摘要保留恢复失败原因（例如 `RECOVERY_NO_CAPACITY`）以及队首原因。后续重评可能转为让位，也可能转为恢复。

收尾的原始规则版本、规则事实及证据引用保存在 `decision`、`rule_check`、`rule_check_evidence` 和 `resource_event`。不合格候选的重评依据通过决策中的目标选择和容量投影编号反查。流程详情只公开结果、原因和关联编号。已确认退出的动作可通过 `exit_action_id` 追溯，接续训练在交卡前取消时没有退出动作。

定时推进开启后，现有调度器在 `next_run_at` 到期时领取流程。等待期间保留原部署的恢复责任，训练分配已回收。每次重评使用最新证据和队列，先检查当前同组队首，随后检查固定修订能否恢复。重复推进和服务重启沿用持久化租约、原操作编号及接续事务。

## 原模型恢复记录

`GET /api/compute/workflows/{id}` 增加 `recovery`，`GET /api/compute/trace/requests/{id}` 增加同一结构的 `recoveries[]`。仅有原部署恢复关系的流程包含该记录。

- `original_deployment_id`、`group_id`、`original_hold_id` 关联原部署、原组与原持有。`restore_revision_id`、`restore_revision_version` 和 `restore_spec_id` 是本次固定依据。
- `reserved_at` 来自恢复预留事件。`restore_reservation_workflow_id` 指向仍生效的恢复预留。`restored_hold_id`、`restored_revision_id`、`hold_started_at` 指向本流程实际建立的持有。新事件记录实际持有编号，旧事件按原组、原部署、固定修订和事件发生时的持有区间查询。
- `stages` 按预留、启动原模型、健康检查、接回流量、恢复通知排列。每步展示结果和 UTC 记录时间，动作存在时返回动作编号、开始和完成时间及失败原因码。健康或接流量等成功结果还要求该阶段的回执字段明确确认。通知仍待核对时，已经接回的流量保留自己的确认结果。
- `step`、`last_error` 和 `next_run_at` 可用于定位当前等待或失败步骤。追溯和工作台共用该记录。

## 取消、失败与重启

| 情况 | 行为 |
|---|---|
| 通知失败或超时 | 撤销 PENDING，原部署保持持有及接流量；不发送 DRAIN。通知的迟到回执不能重新推进终止流程 |
| 摘流后取消 | 对原部署 HEALTH_CHECK、RESUME_TRAFFIC 确认成功后才撤销；不能只清账本 |
| 停服未知、同时取消 | 查询原 STOP；确认已退出后撤销训练并走恢复；不跳过核对 |
| 训练启动失败 / 未知时取消 | 先核对原启动，取得 STOP_JOB 退出确认后回收，继续恢复 |
| 原部署停服失败 / 训练停止失败 | 保留持有和预留/占用保护，不宣称释放；N-12 确认可安全重试时由 ADMIN 处理 |
| 恢复容量或整组健康不足 | 保留恢复责任和等待原因；RESTORE_CHECK 不启动；已经保留恢复资源后的发送前复核失败也不发送 |
| 恢复启动失败 / 未知 | 保留恢复资源和责任；未知只核对，确认失败且 retryAllowed=true 时才允许管理员安全重试 |
| 恢复后健康失败 / 接流量失败 | 保留已恢复持有，未确认接流量前不宣称完成；恢复责任保留 |
| 队首取消或目标改变 | 重评后的原组队首参加仲裁；仍有效但不合格的同组队首保留顺位 |
| 接续写入中途失败 | 让位决策、接续正式预留及责任交接整体回滚。旧流程继续持责，重新推进后仍最多一个接续流程 |

进度、租约、操作键均沿用现有持久机制，操作键为 `workflow:{id}:{step}:{row_version}`。过期领取或服务重启继续核对原操作。事务内只有数据库操作和纯判定；节点、通知、模拟观测采集均在持锁资源事务之外。交接异常整体回滚，不能产生半次交接。[动作核对与人工重试](A800-compute-execution-action-api.md) 继续使用 N-12 的 ADMIN 权限、执行器安全许可及 M-16 审计。N-15 从 [流程告警](A800-compute-governance-trace-alert-api.md) 定位步骤和动作，提交重试原因及页面读取的发送次数。动作回执确认后，由流程推进提交对应账本结果。

## 配置、证据及页面

```yaml
compute:
  runtime:
    mode: SIMULATION
  simulator:
    enabled: true
  workflow:
    enabled: false
    poll-delay-ms: 5000
    simulated-evidence-ttl-seconds: 30
```

模拟器及自动推进默认关闭。开启模拟器时，B 流程在需要观测的步骤从持久模拟节点采集新记录；绝不刷新旧观测时间。TTL 为 1～300 秒，仍受已发布 R-11 和数据资产 maxAgeSeconds 限制；复制配置样例后可用 COMPUTE_WORKFLOW_EVIDENCE_TTL_SECONDS 设置。DEPLOYMENT 观测包含 revisionId、running、acceptingTraffic、inFlightRequests、healthy；当前复用 NODE_WATERMARK 的发布来源及年龄策略，单独的部署数据资产留待后续。来源必须显式登记为 A800_SIMULATOR_V1 后发布，不能冒用真实来源。

`GET /api/compute/runtime` 增加 recoveryWorkflowEnabled 能力标记。工作台在此能力启用时展示单卡、B 组两卡、A 组三卡和 A 组四卡选项，以及显式恢复登记、固定版本、责任及异常。单卡表单仅填写卡数，队列和流程使用后端返回的目标组。VIEWER / REVIEWER 仅查询流程摘要；登记和写操作限 ADMIN / EDITOR，安全重试仅 ADMIN。流程列表/详情移除内部通知对象及领取令牌；Agent 仍走原白名单投影，不加入配置、通知对象或原始回执。

## 隔离验证与操作

必须将 `COMPUTE_ONTOLOGY_MYSQL_URL` 指向有建临时库权限的 MySQL 8 服务，账号和密码从 `COMPUTE_MYSQL_USERNAME` / `COMPUTE_MYSQL_PASSWORD` 注入。辅助类仅创建并清理带随机后缀的 m01_test_business / m01_test_platform 库。测试自行发布隔离规则、声明恢复需求、初始化模拟节点；禁止把测试步骤用于刷新共享库。

```powershell
$env:COMPUTE_ONTOLOGY_MYSQL_URL = 'jdbc:mysql://<测试主机>:<端口>/mysql?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true'
$env:COMPUTE_MYSQL_USERNAME = '<测试用户>'
$env:COMPUTE_MYSQL_PASSWORD = '<测试密码>'
$env:COMPUTE_MYSQL_SMOKE = 'true'
mvn -f bemodel-server/pom.xml '-Dtest=ComputePreemptionDatabaseTest,ComputeRecoveryMigrationTest,ComputeBWorkflowHttpTest,ComputeWorkflowDatabaseTest' test
```

浏览器验收可对 ComputeBWorkflowHttpTest 单独设置 COMPUTE_BROWSER_DEMO=true。测试完成实际 HTTP 闭环后把临时后端地址写入 `$env:TEMP\b-workflow-browser-ready.txt`；另开 Vite 并设置 VITE_API_TARGET 指向此地址、VITE_PORT 为独立端口。隔离账号密码在测试类中声明，仅供此次测试。界面选择模型 B 并填写恢复需求。第一笔 B 组两卡申请从预留、通知推进到运行时，再提交一笔两卡申请并入队。停止第一笔后推进到让位，在流程详情打开接续流程。确认接续训练运行后停止并推进到恢复、健康检查、接回流量和 DONE。创建 `$env:TEMP\b-workflow-browser-done.txt` 后测试清理；最长等待 12 分钟，超时计失败。实际执行结果见 [验收记录](A800-compute-acceptance.md)。

恢复状态页面可为 `ComputeBWorkflowHttpTest` 设置 `COMPUTE_RECOVERY_BROWSER_DIR` 指向本轮新建的临时目录。测试会写入 `browser-ready.json`，包括临时后端地址、正常恢复、等待资源、人工处理的流程编号及申请编号。将 Vite 的 `VITE_API_TARGET` 指到该后端。在工作台核对正常恢复五步和等待下次检查时间，再从告警打开失败动作，使用就绪文件中的原因执行重试，检查工作台和追溯结果。完成后在该目录创建 `browser-done`，HTTP 测试继续核对发送次数及账本。等待上限为 12 分钟。

若缺少数据库、浏览器或测试失败，必须记录未验证项；不能把条件跳过当作通过。`ComputePreemptionDatabaseTest` 覆盖 B 组单卡的 FLEX 回退、B 组等待、队列改选、单卡与两卡接力和两卡恢复，也覆盖 A 组三卡与四卡双向接力、卡数与整组持有、固定版本、恢复容量不足、第四张卡异常及健康检查后接回流量。
