# M-12 / N-20 算力助手

助手把自然语言映射到现有查询、申请规划和受控写操作。申请确认提交、停止和取消沿用现有权限和业务服务。

业务库无新增迁移；平台库仍为 V9。

## 接口与权限

| 接口 | 权限 | 行为 |
|---|---|---|
| POST /api/compute/assistant/ask | ADMIN / EDITOR / REVIEWER / VIEWER | 提问或补充草稿。申请规划额外要求 `REQUEST_SUBMIT` |
| POST /api/compute/assistant/plan | ADMIN / EDITOR | 校验草稿并返回只读资源预估及确认凭证 |
| POST /api/compute/assistant/actions | ADMIN / EDITOR | 确认提交申请、停止流程或取消申请，必须传布尔值 `confirm=true` |

```json
// 提问
{"question":"申请 3 的状态"}
// 停止（二次确认）
{"intent":"STOP_WORKFLOW","id":2,"confirm":true}
```

`ask` 的问题最长 500 字符。业务错误沿用 HTTP 200、`code=500`；匿名 401；角色不允许写操作 403。

## 意图与工具

| 意图 | 识别要点 | 调用的后端能力 | 额外权限 |
|---|---|---|---|
| `GROUPS` | 卡组、资源、空闲、占用、显卡 | 卡组查询（含实际持有、待生效预留、不可分配原因） | 资源查询 |
| `REQUEST` | 申请 + 编号 | 申请详情与作业历史 | 申请查询（VIEWER 不可） |
| `WORKFLOW` | 流程 + 编号 | 流程详情与动作摘要 | 流程查询 |
| `JOB` | 作业 + 编号 | 作业详情、所属申请与受管流程 | 申请查询 |
| `QUEUE` | 队列、排队、队首 | 待调度队列（位置、目标、原因） | 队列查询 |
| `ALERTS` | 告警、未读、异常 | 告警列表与未读数 | 动作回执查询 |
| `GOVERNANCE` | 治理、数据质量、问题 | 治理问题列表 | 证据查询 |
| `TRACE` | 追溯、证据链、决策、快照 | 申请 11 段证据链 | 申请查询（VIEWER 不可） |
| `REQUEST_DRAFT` | 例如「我要两张卡跑训练」 | 提取候选需求、补问、校验和容量预估 | 申请提交 |
| `STOP_WORKFLOW` | 停止、中止、停掉 + 流程编号 | 仅生成待确认动作 | 助手写权限 |
| `CANCEL_REQUEST` | 取消 + 申请编号 | 仅生成待确认动作 | 助手写权限 |

已有查询和停止、取消的编号从问题里提取，缺失时返回补问。助手调用每个工具前按 M-16 权限目录检查角色；无权时返回 `DENIED` 说明，不返回任何业务字段。写动作在 `ask` 阶段只返回 `needsConfirmation=true`，真正执行必须再调用 `actions` 并显式确认。

## N-20 规划和确认提交

首轮 `ask` 返回 `intent=REQUEST_DRAFT`、可编辑的 `draft`、`missingFields` 和补问。显式说「训练」时，后端可按已登记的 `TRAINING` 查找任务类型编号。员工、项目和其他任务类型编号由用户填写，预览时通过申请服务检查已登记记录。无需推断当前账号的员工编号。

用 `ask` 的可选 `draft` 携带已经填写的字段，`question` 提供自然语言补充。页面同样支持直接填写，使用 `POST /api/compute/assistant/plan` 提交 `{"draft":{...}}`。

| 草稿字段 | 说明 |
|---|---|
| `employeeId`、`projectId`、`taskTypeId` | 已登记的正整数编号 |
| `requestedGpuCount` | 1～32767 |
| `memoryBytes`、`vramBytesPerGpu` | 非负整数字节数。支持带单位的文本，`GB` 使用十进制，`GiB` 和简写 `G` 使用二进制 |
| `imageRef` | 镜像引用 |
| `gpuInterconnect` | 选填。无互联要求时可明确填写 `NONE`，缺失时容量规则可能返回未知 |

编号和字节数可以用十进制字符串，便于网页保留 64 位整数精度。草稿字段齐全后，`needsConfirmation=true`。响应带 `references`（员工代码、项目和任务类型名称），以及 `estimate` 的 UTC 判断时点、发布规则集合编号、目标卡组、容量结果、选择状态和原因。使用当前生效规则、节点观测与账本只读重算。缺少生效规则时预估显示 `UNAVAILABLE` 及原因，合法申请仍可提交。预估期间没有持久化申请、快照、队列、预留或作业。

响应中的 `action` 为 `{"intent":"SUBMIT_REQUEST","confirmationToken":"…"}`。确认请求仅接收这两个字段及 `confirm: true`。凭证绑定登录用户、规范化申请内容和服务端生成的 `clientRequestKey`，有效期 30 分钟。修改内容须重新预览。执行时重查权限和参数，调用 [N-01 申请服务](A800-compute-request-api.md)。在有效期内重放同一个凭证时，返回同一笔申请的最新状态。成功响应示例：

```json
{"intent":"SUBMIT_REQUEST","id":25,"executed":true,"state":{"requestId":25,"status":"SUBMITTED"},"authorizesExecution":false}
```

可继续提问「申请 25 的状态」。`SUBMITTED` 表示登记成功，调度仍由原审批、队列和预留流程推进。

## 返回结构

```json
{
  "question": "流程 2 的进度",
  "intent": "WORKFLOW",
  "params": {"id": 2},
  "answer": "流程 #2 当前步骤 RUNNING，状态 RUNNING，恢复状态 WAIT_RESOURCE，共 1 个动作。步骤推进以流程记录和动作回执为准。",
  "facts": {"id": 2, "step": "RUNNING", "status": "RUNNING", "actions": []},
  "citations": [{"kind": "WORKFLOW", "id": 2}, {"kind": "DECISION", "id": 2}],
  "needsConfirmation": false,
  "action": null,
  "llm": "RULE",
  "authorizesExecution": false
}
```

- `answer` 只复述 `facts` 里的后端字段；批准、启动、恢复等结论一律以正式决策和账本为准，助手不做推断。
- `citations` 给出申请、作业、流程、决策、快照、告警或问题编号，可回到追溯页逐段核对。
- `llm` 取值：`RULE`（规则命中）、`LLM`（模型辅助分类或提取候选字段）、`LLM_FALLBACK`（模型输出不可用已回退）、`DISABLED`（未配置 Key，规则未命中时直接澄清）。
- `authorizesExecution` 固定为 `false`。

## 模型辅助理解和提取

- 规则路由未命中，或已识别申请意图但卡数未识别时，可按现有配置调用一次 `COMPUTE_INTENT`，默认超时 8 秒（`deepseek.call-timeouts.COMPUTE_INTENT`）。
- 草稿提取的白名单为卡数、内存、显存和镜像。候选值必须是用户原话里的连续片段，并经过服务端格式校验。空 Key、不可用或不合格返回都保留确定性提取和补问入口。
- 查询分类的系统提示要求只输出 `{"intent":"...","id":数字或null}`；拒绝额外字段、尾随内容、非整数、非正数与 long 越界。带编号的只读意图还须与用户问题中唯一、完整的十进制编号一致，不能截断或编造编号。
- 编号缺失、主体不明确或编号非法时直接澄清，不再交给模型猜测。`GPU` 大小写均可识别；“停止作业 2”不会被当成“停止流程 2”，“取消流程 3”不会被当成“取消申请 3”。模型补充分组等只读意图，不能产生写动作。
- 模型输出不进入答案正文，不生成业务事实；解析失败、超时、无 Key 都回到确定性澄清话术。
- 医疗提示词和医疗路由不参与：算力模式已隔离 `/api/cs`、`/api/knowledge`、`/api/llm/log` 等入口，助手使用独立提示词。
- 算力配置模板通过 `DEEPSEEK_API_KEY`、可选 `DEEPSEEK_BASE_URL` 和 `DEEPSEEK_MODEL` 配置提供方。当前实测模型为 `deepseek-flash`，分类输出上限 256 token。Key 仅配置于进程环境或本机忽略文件，不能写入版本库；普通 Surefire 回归继续强制空 Key，不访问真实模型。
- 复用 `bm_llm_log` 记录 `COMPUTE_INTENT`、模型、提供方、版本、耗时与传输成败。传输成功不等于分类通过白名单校验；最终路由以回答的 `llm` 为准。算力分类失败只保存 HTTP 状态或异常类型，不保存提供方可能回显凭据的错误正文。助手的追溯事实排除人员身份字段。

## 写动作边界

`actions` 支持 `SUBMIT_REQUEST`、`STOP_WORKFLOW` 和 `CANCEL_REQUEST`。

- `SUBMIT_REQUEST` 复用现有申请服务，只登记申请。

- `STOP_WORKFLOW` 调用流程停止接口，只把流程标记为请求退出；是否回收以流程推进、停机确认和账本为准，不直接改分配或持有。
- `CANCEL_REQUEST` 若申请已有受管流程则走流程取消，否则走 N-01 的申请取消；仍受 N-01 的“已进入调度不可直接取消”限制。
- 没有新增“助手专用”数据库写语句，也没有跳过通知、健康检查或恢复责任的入口。

## 调用示例

```powershell
$baseUrl = 'http://127.0.0.1:18080'
$headers = @{ Authorization = "Bearer $token" }
$ask = @{ question = '卡组状态' } | ConvertTo-Json
Invoke-RestMethod -Uri "$baseUrl/api/compute/assistant/ask" -Method Post -Headers $headers -ContentType 'application/json' -Body $ask

$assistant = "$baseUrl/api/compute/assistant"
$first = @{ question = '我要两张卡跑训练' } | ConvertTo-Json
$draft = (Invoke-RestMethod -Uri "$assistant/ask" -Method Post -Headers $headers -ContentType 'application/json' -Body $first).data.draft
$complete = @{
    question = '员工 1，项目 1，内存 32 GiB，单卡显存 16 GiB，镜像 demo/train:v1'
    draft = $draft
} | ConvertTo-Json -Depth 8
$preview = (Invoke-RestMethod -Uri "$assistant/ask" -Method Post -Headers $headers -ContentType 'application/json' -Body $complete).data
# 核对 $preview.draft、$preview.references、$preview.estimate 后再确认。
$confirm = @{ intent = $preview.action.intent; confirmationToken = $preview.action.confirmationToken; confirm = $true } | ConvertTo-Json
Invoke-RestMethod -Uri "$assistant/actions" -Method Post -Headers $headers -ContentType 'application/json' -Body $confirm

$stop = @{ intent = 'STOP_WORKFLOW'; id = 2; confirm = $true } | ConvertTo-Json
Invoke-RestMethod -Uri "$baseUrl/api/compute/assistant/actions" -Method Post -Headers $headers -ContentType 'application/json' -Body $stop
```

## 页面

`/compute/assistant`「算力助手」：示例问题、问题输入、意图标签、事实回答、依据编号、结构化事实折叠区，以及写动作的二次确认。申请可继续用文字补充，也可编辑表单。修改预览字段后须重新预览；提交成功后可以直接查询真实申请状态。VIEWER / REVIEWER 可以继续使用只读问答。

## 验证

- N-20 的 HTTP 和浏览器验收参见 [隔离验收记录](A800-compute-acceptance.md)。
- `ComputeAssistantRouterTest` 6 项：只读意图、写动作、缺编号澄清、无关问题、完整正整数与越界、写操作主体隔离。
- `ComputeAssistantModelHttpTest` 通过本机 HTTP 模型端点验证网关、固定提示与参数、合法分类、编造/溢出编号、越权、非白名单/额外字段/非 JSON、503、超时、审计脱敏和业务账本不变。显式 `COMPUTE_ASSISTANT_MODEL_DEMO=true` 与 `COMPUTE_ASSISTANT_MODEL_CONFIG` 可从本机忽略文件加载真实模型，并用 ready/done 文件保留隔离后端验收；默认不读取真实 Key、不等待页面操作。
- `ComputeBWorkflowHttpTest` 增加真实 HTTP 用例：卡组、流程、追溯提问返回对应意图与编号；无关问题返回澄清；停止请求在未确认时返回 500 且不改状态，确认后执行；VIEWER 查申请返回 `DENIED`，写动作 403；匿名 401；所有回答 `authorizesExecution=false`。
- 前端 `vite build` 通过。模型未配置 Key 时只走规则路由，不影响页面与接口。
