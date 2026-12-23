# 身份匹配、缺失联系方式补录与「岚时开发人」接口复盘

> 日期：2026-12-15
> 状态：**复盘完成，待跨仓统一修复**（Android 侧已修复本轮暴露的 4 个问题；中控/岚时侧按 P0/P1 排期；2026-12-23 已落地 App 侧双口径开发人展示与三类显式补录，见 §9）
> 关联代码：`D:\project\xiaochengxu\minishop\minishop-backend\internal\kf`、`internal\lanshi`、`D:\project\wuzhanai`

---

## 0. 结论摘要

1. 真实会话里存在三种来源形态：**只有手机号**、**只有微信号**、**两者都有**，另有**两者都没有（泛化备注）**。
2. 本轮 Android 侧修复了 4 个会直接影响匹配/补录的问题（详见第 5 节）：
   - 单独发送的 11 位手机号被当纯数字噪声过滤；
   - 默认回传条数 N=5，手机号常落在倒第 6 条之外；
   - 聊天页上报没有带 `sender` 方向的结构化 `messages`，中控无法用顾客气泡做手机号匹配；
   - 资料页请求没有携带刚在单聊里读到的手机号。
3. 实测恢复了“资料页展示 `岚时档案号 / 手机号 / 开发人 / 积分`”的能力。
4. 真正尚未闭环的是**中控/岚时侧的联系方式补录**：
   - 手机号补录已有接口（`supplement_his_phone`），但只在聊天页 `show_hint` 中出现，资料页不出现；判断依据是本地 `hub_contacts`，未核对岚时表单缺项。
   - **没有“补录微信号”接口**：没有 `UpdateDossierWx`，也没有 `supplement_his_wx` 事件。
   - **没有“修改岚时开发人”接口**：`belongDevelopId` 只在创建时写入；已有档案无法更新。
5. 另外在同一手机号命中本地旧档、而微信号指向另一个岚时档案时，当前 `findExisting()` 手机号优先，会直接返回手机号命中的档案，**不会合并两键结果，也不会报歧义**。这是串档风险，应列为 P0。

---

## 1. 本轮抽样：三种真实来源形态

在真机上抽样查看了 3 个不同单聊（已匿名，不记录真实昵称/手机号/微信号）：

| 样例 | 标题/备注含手机号 | 聊天消息含手机号 | 资料页含微信号 | 资料页含手机号 | 形态 |
| --- | --- | --- | --- | --- | --- |
| A | 是（标题里带手机号） | 否（当屏消息无） | 是 | 否 | 手机号在备注、微信号在资料页 |
| B | 否（泛化备注） | 是（顾客单独发了 11 位手机号） | 是 | 否 | 两者都有，但手机号藏在聊天消息 |
| C | 否 | 否（当屏消息无） | 是 | 否 | 只有微信号 |

说明：
- 样例 B 正是本轮修复前“手机号没自动用上”的场景：修复前该手机号被过滤，修复后 `msgs` 数从 12→13，中控按手机号命中档案；资料页也带上了 `contact_phone`。
- 样例 A 的备注手机号由 `ExtractPhone(title)` 在聊天匹配入口处理；资料页可通过 `linked_title/title` 再提取一次。
- 样例 C 当前只能靠微信号匹配；只有等后续顾客发手机号或资料页显示电话，才有手机号可补。
- 不把真实样例数据写入任何文档或日志。

---

## 2. 当前 App 实际回传了什么

来源：`WeChatReadService.kt`、`ChatScreenDetector.kt`、`CenterProtocol.kt`。

| 字段 | 当前来源 | 说明 |
| --- | --- | --- |
| `title` | 单聊头像昵称 / 资料页顶部昵称 | 备注名，可能是泛化备注 |
| `linked_title` | `ProfileLinker` 最近单聊标题（5 分钟窗口） | 资料页来源会话 |
| `contact_wechat_id` | 资料页 `微信号:` 行 | 只在员工打开资料页时读取 |
| `contact_phone` | 资料页电话栏优先；否则最近单聊顾客气泡手机号兜底 | **本轮新增兜底** |
| `messages[]` | `ChatScreenDetector.extractMessageItems` | `{sender:"other|self", text, order}`，方向由纵向重叠头像判定 |
| `recent_messages[]` | 同上纯文本数组 | 兼容旧中控；默认 N 从 5 改为 20 |
| `mode` | `peek` / `open_chat` / `open_profile` | 轻量角标 / 点球展开聊天 / 点球展开资料页 |
| `wechat_id` / `self_nickname` | 「我」页 / 本人右半屏头像 | 双开防串号作用域 |

**已修复但值得记录的过滤规则**：
- `MessageTextFilter` 原来是 `^[\d\s.,:;\-+%]+$` 一律当噪声丢弃；顾客单独发 `13800138000` 会被吞掉。现在放行 11 位大陆手机号（可带 `+86`）并保留单测。
- `peek` 请求目前仍只把手机号塞进 `recent_messages` 的 `"手机号 xxx"`，没有发送结构化 `messages`。而中控 `handlePeek()` 的 `peekTexts()` 只认 `structuredCustomerTexts(req.Messages)`，不认 legacy `recent_messages`，所以 `号` 角标可能永远不会亮，只能靠打开后命中。列为 P2 修复项。

---

## 3. 中控当前匹配逻辑复盘

代码：`minishop-backend/internal/kf/center_service.go`。

### 3.1 聊天页 `handleChat` / `resolveChatCustomers`

当前顺序（`resolveChatCustomers`，约 1040 行）：

1. 标题中内嵌的 `#档案号` / 档案号数字（`ExtractEmbeddedCustomerNo`）；
2. 标题中提取 11 位手机号 → `hub_contacts`（`mobile`/`spare_mobile`）；
3. `contact_wechat_id` → `hub_contacts`（`wx_wxid`/`wx_alias`）；
4. 以上任一命中即返回（**步骤 2 和 3 的结果是合并并集的**）；
5. 若为空：查已确认会话绑定 `(wx_account_scope, linked_title)`；泛化备注不信任历史绑定；
6. 若仍为空：非泛化备注才按 `hub_customers.name = title` 精确查；
7. 泛化备注（`美团双眼皮`、`momo` 等）直接返回空，绝不全局按昵称盲配。

`handleChat` 随后（约 807 行）：

- 只有 `resolveChatCustomers` 返回 0 条且 `messages[]` 中有 `sender=other` 的手机号时，才做 `findExisting("", phone)` / 岚时 `CheckOrFindExistingDossier(ctx,"",phone)` → 返回候选，**不自动认领/合并**；
- 只有 1 条本地档案且 `his_user_id` 为空时，才用结构化顾客手机号尝试升级/补绑；
- 多条：`show_candidates`；
- 0 条：`no_match` + hint；非 `open` 模式受 10 分钟静默限制；泛化备注附加禁止盲配提示。

### 3.2 资料页 `handleProfile`

- 同时有 `wechat_id`、`phone` 时，`findExisting(wechatID, phone)` 是**手机号优先、命中即返回**（约 1244 行）：
  - 如果手机号命中档案 X、微信号命中档案 Y，函数直接返回 X 的手机号命中结果，**不会返回 Y，也不会报冲突**。
- 再走 `CheckOrFindExistingDossier(wechatID, phone)`（`internal/lanshi/dossier_create.go` 约 405 行）：
  - 手机号先查 judge + 搜索 + 字段级核验；
  - 手机号无结果后才查微信号；
  - 任何网络/HTTP 错误向上抛，调用方 Fail-Closed。
- 命中 1 条：如果档案没有 `his_user_id` 且岚时开启，走 `resumeProfileWithHIS`；否则 `ensureBinding` + `renderProfileHint`。
  - **重要缺口**：这里只有“绑定会话 + 展示”，**不会把本次读到的微信号/手机号补进 `hub_contacts`**，更没有补进岚时表单。
- 未命中：先查岚时；岚时有 → `adoptDossier` + `ensureBinding`；岚时无 → `prepare_his_create` 建入卡片；岚时网络异常 → `no_match` 提示“查重超时或网络波动”。
- `handleProfile` **不会给响应附加 `pending_phone`**；目前未实现待补录微信号字段。

### 3.3 补录手机号 `supplement_his_phone`

（`center_service.go` 约 2593 行）

- 只通过 feedback 的 `event="supplement_his_phone"` 触发；
- 先查会话绑定/微信号/customer_no 定位 `hub`；
- 手机号来源是 `phone` 字段或内存缓存，缓存来自 `handleChat` 的 `pendingPhoneFor(hub, structuredLatest)`；
- 写入走 `DirectHIS.UpdateDossierPhone`（`internal/lanshi/dossier_update.go` 约 366 行）：
  - `judge/phone` 防撞单；
  - `getCustomerDossierDetail` 拉完整表单；
  - 原主号为空的写主号，否则写备用号；
  - 字段原样回传，不丢其他字段。
- **缺口**：
  1. `pendingPhoneFor()` 只检查本地 `hub_contacts` 是否有该号，不核对**岚时表单**是否已填；本地有、岚时空的情况下不会有补录提示；
  2. 目前只在聊天页 `show_hint` 时计算 `pending_phone`；资料页命中时即使带手机号也不会提示补录；
  3. 没有“补录微信号”对应事件和岚时更新函数。

### 3.4 中控/岚时失败处理

- `handleProfile` 对岚时查重失败会回到 `no_match` + “岚时实时查重超时或网络波动…”；
- `handleChat` 里结构化手机号分支调用 `CheckOrFindExistingDossier` 若返回错误，当前代码不单独返回错误，而是继续落入 `no_match`（容易把“查重失败”误表现为“没有记录”）。建议改为显式失败提示（P0）。

---

## 4. 缺少手机号/微信号/开发人：统一修复优先级

### 4.1 期望的匹配优先级（建议统一为）

1. 标题内嵌档案号（最确定）；
2. 已确认会话绑定（非泛化备注）；
3. **手机号与微信号取并集**：
   - 两个键各自查 `hub_contacts` 和岚时档案（手机号+微信号）；
   - 只有一个 hub 档案且两键一致 → 采用；
   - 两键指向不同档案 / 任一侧多个 → `show_candidates` 或 `no_match` + 人工核实，**禁止静默选手机号**；
4. 泛化备注禁止按昵称盲配；非泛化备注才允许按姓名精确查 `hub.name`；
5. 记录已有其中一个键、本次来源有另一个键 → 优先**补联系方式**，而不是新建档案：
   - 本地 `hub_contacts` 可即时幂等补齐（`wx_wxid/wx_alias/mobile/spare_mobile`）；
   - 岚时表单缺项走“一键补录”显式动作，绝不在无人点击时自动写岚时；
6. 两者都无来源 → `no_match`，引导点开资料页或等待顾客发手机号。

### 4.2 按场景的修复矩阵

| 场景 | 当前行为 | 缺口 | 目标优先级 |
| --- | --- | --- | --- |
| 只有手机号，资料页能读到微信号 | 手机号命中档案；绑定会话；资料页只展示 | 微信号没补进 `hub_contacts`，更没有补进岚时 `wxNumber` | P0 本地补齐；P1 岚时一键补录微信号 |
| 只有微信号，聊天/资料页有手机号 | `handleProfile` 带 `contact_phone` 后手机号可能命中档案；`pending_phone` 资料页不下发 | 资料页无补录手机号入口；本地已存在手机号但岚时空不提示 | P0 资料页也下发 `pending_phone`；以岚时表单缺项为准 |
| 两个都有，且指向同一档案 | 手机号优先 `findExisting` 可命中 | 若两键匹配不同档案会被静默忽略一者 | P0 改为并集 + 冲突候选/拦截 |
| 两个都无，泛化备注 | 禁止盲配，`no_match` | 需要引导资料页/等待信息 | 保持 |
| 本地 hub 有手机号，岚时表单为空 | `pendingPhoneFor` 只看本地 hub_contacts | 不提示补录，岚时永远缺手机号 | P0 判断数据源改为“本地 + 岚时表单”缺项 |
| 岚时开发人为空 | 创建路径未写成功会静默留空；已有档无更新接口 | 已有档无法补开发人 | P1 新增 `UpdateDossierDeveloper` + 明确失败提示 |

### 4.3 缺口的具体待办（P0 / P1 / P2）

#### P0：中控匹配与补录判断（建议先做）

1. `findExisting(wechatID, phone)` 改为**两键并集查询**，返回去重后的档案 ID 列表；调用方按数量走自动/候选/冲突分支。
2. `handleProfile` / `handleChat` 命中唯一档案后，把本次来源提供的另一键幂等写进本地 `hub_contacts`（不覆盖已有不同值，冲突则报警）。
3. `pendingPhoneFor` 扩展：
   - 判断“岚时表单主/备用手机号是否已有该号”，而不只是本地 `hub_contacts`；
   - 来源纳入顾客结构化消息、`title/linked_title` 里的手机号（备注手机号）、`contact_phone`；
   - 在 `handleChat` 和 `handleProfile` 的 `show_hint` 都下发 `pending_phone` / `pending_mask` / `phone_slot`。
4. `handleChat` 中岚时查重异常不要静默进入 `no_match`，返回明确失败 hint，避免员工误判“无档案”。
5. 两键冲突（手机号→档案A、微信号→档案B）必须 `show_candidates` 或明确冲突提示，不能手机号优先直接选 A。

#### P1：岚时更新接口（需同时补三块）

**① 补录微信号（新接口）**

- 在 `internal/lanshi/dossier_update.go` 参考 `UpdateDossierPhone` 增加 `UpdateDossierWx(ctx, hisUserID, wxNumber)`：
  - `judge/wxNo` 防撞（已有归档微信号不允许覆盖；空值则写入 `customerDossierPro.wxNumber`）；
  - 与 `UpdateDossierPhone` 一样先用 `fetchCustomerDossierForm` 拉完整表单，只改 `wxNumber`，其余字段原样回传 `submitDossierUpdate`，保留 `belongDevelopId` 等字段；
  - 失败返回明确的错误结果，不写本地。
- 新增 feedback 事件 `supplement_his_wx`，并给资料页/聊天页 `show_hint` 下发待补录微信号（脱敏）。

**② 补录开发人（新接口，用户本轮特别要求记录）**

- 创建路径（`center_service.go` 约 2012–2036 行）：
  - `GetBelongsDict(ctx)` 获取 `/customerDossierPro/belongs`；
  - `FindDeveloperIDByName(device.StaffName)` 按 `sysUserName`/`name` 匹配 `developList[].id`（UUID）；
  - **当前 `if dict, err := ...; err == nil` 会把字典获取失败静默吞掉**，`developID=""` 仍继续调用 `CreateCustomerDossier`，导致岚时档案“开发人”为空但员工端无感知。
  - 既有档案没有更新路径：`fetchDossierDetail` 只读 `Seats`，`UpdateDossierPhone` 只改手机号。
- 需要新增（建议）`UpdateDossierDeveloper(ctx, hisUserID, staffName)`：
  - 通过 `GetBelongsDict().FindDeveloperIDByName(staffName)` 得到 UUID；
  - 拉完整表单 `fetchCustomerDossierForm` → 仅当 `customerDossierPro.belongDevelopId` 为空时写入该 UUID（已有不同开发人则返回冲突/需人工确认，不静默覆盖）；
  - `submitDossierUpdate` 原样带回其余字段；
  - 返回 `{hisUserID, dossierNumber, developName, developId}`；
  - 新增 feedback 事件 `supplement_his_developer`（或统一 `supplement_his_field`），员工端仅做显式按钮点击，不自动外写。
- 建议同时修复创建路径：字典获取失败/查不到员工 UUID 时，不要静默建档；至少明确记录日志并在响应的 hint 中提示“开发人未匹配，请人工补”，或失败重试。
- ⚠️ 本地 `hub_customer_belongs` 的 `develop` 席位（`ensureDevelopSeat`）≠ 岚时 `customerDossierPro.belongDevelopId`。本地展示“归属开发[郭红阳]”并不能证明岚时开发人字段已填。

**③ 通用字段更新建议**

可将 `UpdateDossierPhone` 的表单读取/提交部分抽成通用 `PatchDossierPro(ctx, hisUserID, patch map[string]any, conflictChecks...)`，手机号/微信号/开发人分别做各自校验，避免三处重复且降低丢字段风险。每次写入必须保留 `user`、`userTags`、`customerDossierPro` 全量原字段（参考 `dossier_update.go:400-443`）。

#### P2：体验和验证

1. App `peekIfNeeded()` 目前 `recent_messages="手机号 xxx"`，`handlePeek` 只认结构化 `messages`，导致“号”角标不亮；可让 peek 携带一条只含顾客手机号的结构化消息，或后端 `peekTexts` 兼容 `contact_phone`。
2. App “补录手机号”面板改名/扩展为“补录联系方式”，支持手机号、微信号、开发人三类缺失项，显示脱敏值与冲突状态。
3. 为 `ChatScreenDetector.extractMessageItems` 补头像方向单测（仅 JVM/Instrumentation 只读，不引入任何点击）；为后端 `dossier_update_test` 补微信号/开发人失败、冲突、保留原字段用例。

---

## 5. 本轮 Android 侧已修（便于回溯）

| 提交 | 内容 |
| --- | --- |
| `1bcd7e5` | `ChatMessage` 结构化消息：`messages[{sender,text,order}]`；方向按与文字气泡纵向重叠的头像判定（左=other，右=self）；`ReadReport` 序列化 `messages`；`open_chat` 携带结构化消息 |
| `37cd948` | `MessageTextFilter` 放行 11 位大陆手机号；新增单测 |
| `6c9fe5b` | 默认回传条数 N 5→20；`lastChatPhone` 兜底带入 `contact_phone`/`ProfileContext`；带 hint 的 `no_match` 不再 5 秒自动关闭（仅空 no_match 自动关） |
| `65be81d` | 文档默认值同步 |

实测：单聊 `msgs=12→13` 后点球命中档案，资料页展示档案号/手机号/开发人/积分；中心返回成功 `http code=200`。

---

## 6. 验收测试清单（后续统一修复时）

| # | 场景 | 预期 |
| --- | --- | --- |
| 1 | 只有手机号记录 + 资料页有微信号 | 本地 hub 补 `wx_wxid/wx_alias`；显示“可补录微信号”；岚时 `wxNumber` 为空时可一键补录 |
| 2 | 只有微信号记录 + 聊天有手机号（含单独 11 位） | 聊天/资料页都能匹配；岚时手机号为空时显示“可补录手机号”，确认后走 `UpdateDossierPhone` |
| 3 | 两键指向同一档案 | 一次命中，不产生候选/重复绑定 |
| 4 | 手机号→档案A，微信号→档案B | `show_candidates` 或冲突提示；禁止自动选 A |
| 5 | 本地 `hub_contacts` 有手机号，但岚时表单手机号为空 | 仍提示补录（当前会漏） |
| 6 | 岚时开发人为空、员工点击补录开发人 | 调用新增 `UpdateDossierDeveloper`，其他字段保留，返回成功提示 |
| 7 | 岚时开发人已被他人填写 | 不覆盖，提示需人工确认 |
| 8 | 字典取不到员工 UUID | 创建/补录明确失败提示，不能静默留空 |
| 9 | 泛化备注无任何键 | 不盲配、不根据标题新建/合并 |

代码位置以当前快照为准，后续修复后请同步更新行号。

---

## 7. 参考

- 跨仓权威规范：`D:\project\xiaochengxu\docs\04-私域双通道融合(wechat-mgr与wuzhanai)及AI旁路规范.md` §2.3.1
- App 侧文档：`docs/INTEGRATION.md`（接口字段）、`docs/UI-FIELDS.md`（资料页字段）
- 关键源码：
  - `minishop-backend/internal/kf/center_service.go`：`handleChat` / `handleProfile` / `resolveChatCustomers` / `findExisting` / `pendingPhoneFor` / `supplementHisPhone` / `handlePeek`
  - `minishop-backend/internal/lanshi/dossier_create.go`：`CheckOrFindExistingDossier` / `GetBelongsDict` / `FindDeveloperIDByName`
  - `minishop-backend/internal/lanshi/dossier_update.go`：`UpdateDossierPhone` / `fetchCustomerDossierForm` / `submitDossierUpdate`

---

## 8. 补充发现（2026-12-15 15:30）：卡片里的「开发[郭红阳]」不是岚时当前开发人

实测：岚时后台当前开发人显示为 **李贝贝**，但悬浮窗「档案与资产」仍显示「归属：开发[郭红阳]」。

**根因（显示语义错位，不是 App 渲染错误）**：

1. `center_service.go` 的 `archiveCard()` 只读本机 MySQL 的 `hub_customer_belongs` 席位：
   ```go
   s.DB.Where("hub_customer_id = ?", hubID).Order("id ASC").Find(&seats)
   // ArchiveSeat{Role: seat.BelongRole, Name: seat.StaffName}
   ```
2. App 的 `HintOverlayManager.kt` 只是把 `archive.seats` 原样拼成「归属：开发[...]」。
3. 这个本地 `develop` 席位并不等于岚时 `customerDossierPro.belongDevelopId`：
   - `internal/service/hub_his_daily_sync.go` 的 `syncSeats(..., includeDevelop=false)` 回刷时**故意跳过 develop 席位**（首建档死保），只有新建档案时 `includeDevelop=true`；
   - `internal/wechatmgr/sync_worker.go` 新建本地档案时，把微信同步数据里的 `EmployeeName` 写成本地 develop 席位（`assigned_by=wechat_mgr`），它不一定是岚时当前开发人；
   - 点同步服务 `HubHISSyncService` 只同步积分/订金/余次等资产，不同步席位。
4. 生产只读核对（按该顾客档案）：
   - 本地 `hub_customer_belongs`：`belong_role=develop, staff_name=郭红阳, assigned_by=wechat_mgr, assigned_at=2026-11-05`；
   - 该记录 `his_user_id` 已绑定，但本地没有保存岚时 `belongDevelopId` / `developName` 快照；`archiveCard` 也没有实时拉取岚时开发人。

**结论**：本地 `hub_customer_belongs.develop` 是「首建档/业绩归属席位」，用于保护期与归属告警；岚时 `belongDevelopId` 是「岚时当前开发人」。当前卡片把前者当成后者展示，且按首建档死保规则永不回刷，所以岚时改成李贝贝后，卡片仍会一直显示郭红阳。

**建议修复顺序（需产品确认口径）**：

1. **P0 显示修正（不动本地归属）**：`archiveCard` 对有 `his_user_id` 的档案，从岚时 `customerInfo.BELONG.developName` / `getDossierSnapshot().Seats` 取当前开发人，作为新可选字段 `his_develop_name`（或 `his_seats`）下发；App 单独显示「岚时开发人：李贝贝」。本地 `seats` 保留并明确标成「中枢归属开发：郭红阳」（或不再和岚时字段混用同一个「开发」标签）。`GetDossierSnapshot` 调用加 1–2 秒超时并降级回本地，不能让面板读取被岚时拖死。
2. **P1 统一口径**：确认业务上「保护期/业绩归属」用本地首建档席位，还是跟随岚时 `belongDevelopId`；若让本地跟随岚时，需要改 `syncSeats(includeDevelop=false)` 的规则并写 `hub_customer_belong_logs` 审计，**不能直接覆盖**。
3. **P1 文档修订**：`13-WP27` 中“展示岚时档案详情卡（开发/运营/顾问）”与当前实现的本地席位口径对齐；写清两者区别。
4. **补充**：前面 §4 的 `UpdateDossierDeveloper`（写入岚时开发人）与本节「读对岚时开发人」是两件事，必须分别修复；只加写接口而不改显示，悬浮窗仍然会显示本地首建档人。

---

### 8.1 2026-12-23 复核案例：档案号 `261215131429`

用户反馈「这个顾客开发对不上」后，按同一档案号做了只读核对（2026-12-23 11:40 左右，Asia/Shanghai）：

| 口径 | 值 | 来源 |
| --- | --- | --- |
| 中枢主档 | `id=139519`、`customer_no=261215131429`、`his_user_id=23767979`、`stage=communicating`、`protect_status=public_pool`、`status=1` | `minishop.hub_customers` |
| 中枢唯一归属席位 | `belong_role=develop`、`staff_name=孔鹏程`、`staff_id=NULL`、`assigned_by=wechat_mgr`、`assigned_at=2020-09-05 20:08:37` | `minishop.hub_customer_belongs`（无 belong_logs，也无 counselor/butler 等其他席位） |
| 中枢主档时间 | `created_at=2026-11-27 17:44:59`，`updated_at=2026-12-16 14:11:00`，`last_followup_at=2020-09-05 20:08:37` | `minishop.hub_customers` |
| **岚时当前开发人** | **`BELONG.develop=李贝贝`**；`GetDossierSnapshot(23767979)` 返回 `dossierNumber=261215131429`，Seats 仅 `role=develop, name=李贝贝` | 生产只读调用岚时 `/customerInfo` + `GetDossierSnapshot`（临时探针已删除，未写库） |
| 岚时咨询记录（背景） | `dossierNumber=261215131429`、`registerDate=2026-12-15 15:45`、`counselorName=李贝贝`、`dossierSource=医美APP/美团` | `D:\project\数据分析\his_consult_2026_dec.jsonl`（12/18 导出） |
| 当前员工表 | 李贝贝：`staff.id=10`、`status=active`；`staff` 表中查不到孔鹏程 | `minishop.staff`（17 人） |

**结论**：这不是同一字段的两个来源打架，而是两个语义：

1. `孔鹏程` 是 **2020-09-05 加微信时的历史员工/首加微信归属**；`hub_customer_belongs.develop` 在 2026-11-27 由 `wechat_mgr` 同步创建时按 `EmployeeName + addedAt` 写入；`assigned_by=wechat_mgr`、`assigned_at=2020-09-05` 与 `sync_worker.go` 的“新建本地档案写 develop 席位”逻辑一致。之后 `syncSeats(includeDevelop=false)` 回刷时刻意跳过 develop，本地主档虽在 2026-11-27 建立、12-16 更新，这个席位也不会跟随岚时变化。
2. `李贝贝` 是 **岚时档案当前 `BELONG.develop`**（今天实时只读校验）；她也是 12-15 这条医美APP/美团咨询记录里的 `counselorName`。`staff` 表里她是 active 员工。
3. 当前 `archiveCard()` / 员工端“所属开发”仍只读本地 `hub_customer_belongs`（本地唯一 develop 席位=孔鹏程），没有下发岚时当前开发人。线上二进制构建于 2026-12-20 23:00，未包含 `his_develop_name`/`his_seats` 字段；助手端也没有消费 `his_develop` 的代码。因此用户看到：**本地“所属开发/归属开发”= 孔鹏程，岚时“开发人”= 李贝贝**。
4. 这次核对**不是微信 8.0.81 无障碍问题的新症状**，也不涉及顾客身份串档：主档唯一、his_user_id 一致、联系方式唯一、无重复主档/别名；是 §8 已记录但尚未实施的“岚时开发人显示口径”待办在真实顾客上的再次复现。

**处理建议**：按 §8 的 P0 做“双口径并存”显示——保留并改名为「中枢首加微信开发：孔鹏程」，另加「岚时当前开发人：李贝贝」（从 `BELONG.develop` 实时读取、短超时降级），不要让“开发”一个标签同时承担两种含义；若业务决定“开发”只认岚时当前开发人，再按 P1 单独评审本地席位回刷规则，**禁止直接覆盖本地席位**。

---

## 9. 2026-12-23 跨仓修复记录（App 侧）

1. **双口径展示落地**：`ArchiveCard` 新增可选字段 `his_develop_name`（`CenterProtocol.kt`），App 在「档案与资产」卡单独展示「岚时开发人：…」；本地 `seats` 保留并明确标为「中枢归属：…」，二者不再共用模糊的「归属」标签；旧中控缺省该字段时保持向后兼容。*（2026-12-23 17:xx 用户要求「中枢归属这个不要」，该行已于 §10 移除展示；`seats` 字段仅保留协议兼容。）*
2. **三类缺失项显式补录**：`CenterResponse` 新增可选字段 `pending_wx` / `pending_wx_mask` / `pending_developer`；`HintOverlayManager` 新增 `SupplementWxUi`、`SupplementDeveloperUi` 纯辅助对象，补录面板在现有手机号补录外渲染微信号/岚时开发人按钮。所有按钮仅在员工主动点击时触发，统一复用 `mutationInFlight` 单飞锁与 `requestSeq` / `isWechatForeground` 离屏防过期；按钮文案只展示脱敏值，绝不渲染 `session_cached` 哨兵。
3. **反馈协议补齐**：`CandidateFeedback` 新增可选 `linked_title` 序列化，支持 `supplement_his_wx`（携带 `contact_wechat_id` 实际微信号或回传 `pending_wx` 哨兵由服务端缓存解析）与 `supplement_his_developer` 事件；所有写入仍只由显式点击触发，App 本地不落任何聊天/联系方式明文。
4. **验证**：补充 JVM 单测覆盖新字段解析、旧中控缺省兼容、哨兵不泄露到按钮文案及反馈字段序列化；通过本地静态零写入扫描（0 命中）与 GitHub Actions 云端 `assembleDebug` + `testDebugUnitTest`。

---

## 10. 2026-12-23 第二轮：按现场要求移除「中枢归属」展示

用户看过 `261215131429` 的新版双口径卡片后明确要求：**「中枢归属这个不要」**。

- **App 改动（commit `9ee3f3b`，GitHub Actions run `51297644249`）**：
  - `HintOverlayManager.assetView()` 不再渲染 `archive.seats`，即去掉「中枢归属：开发[孔鹏程]」行；仅保留「岚时开发人：李贝贝」。
  - `appendHintRows()` 过滤 `归属：` 开头的旧本地归属摘要行，避免「跟进话术」tab 又重新显示同一条中枢归属。
  - `ArchiveCard.seats` / 后端 `his_develop_name` 字段均保留，仅做展示层隐藏，保持旧版中控/旧版 App 协议兼容；未改数据库，也未覆盖本地 `hub_customer_belongs`。
- **保留项**：`跟进话术` 中的保护期提示 `⚠️【保护期档案·归属开发：孔鹏程】请勿重复建档` 是防重复建档告警（由 `protectionNotice` 生成），不是「中枢归属」字段，且本地主档为 `public_pool`，暂未要求隐藏；如现场要求也不显示该保护提示，需单独确认业务口径。
- **真机验证**：新 APK 覆盖安装后，打开 `261215131429` 单聊点悬浮球——档案卡显示 `岚时开发人：李贝贝`，不再出现 `中枢归属`；`跟进话术` tab 不再出现普通 `归属：…` 行，保护期提示仍在。单聊识别 `detect ok title_len=16 msgs=9` 正常。
