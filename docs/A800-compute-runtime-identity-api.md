# M-08 容器实例归属与历史

页面 `/compute/runtime-identities` 保存容器稳定编号、带来源的观测、经人工核实的作业/部署归属，以及容器重建后的历史关联。容器观测和归属关联独立于正式决策、分配、持有、作业及执行器；任何登记或结束关联都不改变这些业务账本，返回 `authorizesExecution=false`、`schedulingEvidence=false`。

## 数据与身份

业务库 V18 新增四表，平台库仍为 V9，业务表共 52 张：

| 表 | 内容 |
|---|---|
| `compute_runtime_report` | 节点标识、运行时、REAL/SIMULATED 来源阶段、来源、报告编号与内容摘要、采集/接收时间、节点 GPU 清单、登记人 |
| `compute_runtime_instance` | 节点范围内的完整运行实例编号；Docker 必须是 64 位完整 ID，不能用会重用的名称或短 ID |
| `compute_runtime_observation` | 每次报告的容器名称、状态、请求可见 GPU UUID 及身份是否完整 |
| `compute_runtime_binding` | 固定观测、业务节点、作业或部署修订、派生项目与责任人、原绑定关联和一次性结束时间 |

实例身份为 `(node_key, source_kind, runtime_kind, instance_key)`，真实与模拟实例分开。报告、实例与观测由触发器禁止修改和删除；绑定只允许首次填写结束时间，不能覆盖主体、项目、负责人或核实依据。重建使用新实例与新绑定，`replaces_binding_id` 保留原关联且只能接续一次。审计事件同事务写入，失败则登记、绑定或结束关联整体回滚。

同一节点/来源阶段/运行时/来源/报告编号重复提交时核对内容摘要，内容相同返回原报告，内容不同拒绝。清单顺序规范化后计算摘要。较晚收到的旧观测进入历史，最近状态按采集时间排序，不能以接收顺序覆盖新状态。报告中没有出现的旧容器不自动当作退出。

## API 与权限

全部接口要求 JWT 并声明 M-16 操作。`RUNTIME_IDENTITY_QUERY` 仅 ADMIN / EDITOR；`RUNTIME_IDENTITY_WRITE` 仅 ADMIN。VIEWER / REVIEWER 不能读取含内部容器名称及责任人的原始视图，也不能登记或核实归属，匿名返回 401。字段目录标注容器名称、核实依据及人员身份的敏感边界，未向通用知识库、助手或 MCP 增加容器原始明细工具。

| 接口 | 用途 |
|---|---|
| `GET /api/compute/runtime-identities` | 分页实例及最近观测、当前关联；可选 `nodeKey`、字面匹配的 `namePrefix`，每页最多 100 条 |
| `GET /api/compute/runtime-identities/{id}` | 该实例完整观测与绑定历史 |
| `POST /api/compute/runtime-identities/reports` | 管理员登记只含白名单字段的采集报告；单报告最多 64 GPU、1000 实例 |
| `POST /api/compute/runtime-identities/{id}/bindings` | 引用最新观测，显式核实作业或固定部署修订；可指定重建前绑定 |
| `POST /api/compute/runtime-identities/bindings/{id}/close` | 引用最新 EXITED 观测，结束关联；不释放 GPU 或关闭持有 |

归属请求示例：

```json
{"observationId":12,"deploymentRevisionId":2,"replacesBindingId":3,"reason":"已核对新容器属于原固定修订，旧容器退出观测已采集"}
```

`jobId` 和 `deploymentRevisionId` 必须且只能提供一个，项目与负责人从对应申请或部署派生，调用方不能自报。必须核对节点完整 GPU 清单中的 UUID 和卡号与业务资产一致，容器请求可见 GPU 属于作业使用卡或部署原卡组；未知、不完整、跨节点或跨组标识保持阻断。CPU 辅助容器允许 GPU 清单为空，但仍核对整台物理节点身份。

容器名称、镜像名称或采集端标签不能自动成为归属结论。新绑定必须引用最新 RUNNING 观测；容器重建还要求原实例最新观测为 EXITED，业务主体、固定修订、节点、来源阶段及运行时一致。未确认关联保留 `UNATTRIBUTED`，不推断已有容器属于样例员工、项目或部署。

`GET /api/compute/trace/requests/{id}` 增加 `runtimeBindings`，按作业关联保留完整实例编号、报告引用、来源阶段及重建链，排除原始容器名称、人员身份及核实备注。它不把容器登记当作申请已批准或作业已启动。

## 只读实机采集器

`tools/collect_runtime_identities.py` 仅执行固定的 GPU 身份与 Docker 查询，不运行、停止或删除容器。需要本机 Python 和 `paramiko`，凭据仅从忽略的本机配置读取。配置键为 `A800_SSH_HOST`、可选 `A800_SSH_PORT`、`A800_SSH_USERNAME`、`A800_SSH_HOST_KEY_SHA256`，以及 `A800_SSH_KEY_FILE` 或 `A800_SSH_PASSWORD`。SSH 主机指纹必须与预先核实值一致，校验通过前不发送认证凭据。

```powershell
python tools/collect_runtime_identities.py --config bemodel-server/.env.properties --output .local/runtime-identities.json
# 如需登记到后端，先通过正常登录取得 token，并只在进程环境配置 COMPUTE_RUNTIME_API_TOKEN。
python tools/collect_runtime_identities.py --api-url http://127.0.0.1:18091
```

采集器对节点内卡号解析 GPU UUID；仅在 NVIDIA runtime 生效时读取可见设备配置。按 GPU 数量申请但没有明确设备标识、未知 UUID 或手工设备挂载时标记未完整解析，不能当作已核对的空闲或健康资源。清单表示请求可见设备，不是实时 GPU 使用率或进程占用证明。采集失败明确报错，不补零。

上传使用进程环境中的 Bearer token，HTTP 仅允许本机地址，远端须 HTTPS；不跟随重定向。报告不含环境变量、命令、挂载、原始 Docker inspect 报文或凭据。原始实例名称属于内部信息，报告应保存于忽略目录，不提交仓库。

## 验收与后续边界

`ComputeRuntimeIdentityDatabaseTest` 覆盖 V17→V18、空库最新与重复迁移、历史不可变、重复/乱序/并发报告、跨组及未知 GPU、派生责任人、重建接续、确认退出、审计失败回滚和追溯投影。`ComputeRuntimeIdentityHttpTest` 验证真实 HTTP、四种角色及匿名、参数与字面筛选。采集器另有标准库单测。

真实采集和受控容器重建的实际结果记录于 [验收文档](A800-compute-acceptance.md)。实机采集身份记录可在模拟运行环境中只读登记；全局 REAL 执行模式仍未启用，不代表已接入 N-16 完整监控、N-17 生产执行器或 N-18 未知占用治理。真实业务资产和员工组织对齐必须使用核实后的登记，不能自动将已有服务器工作负载挂到演示项目。
