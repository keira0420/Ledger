# Ledger｜多轮记账 Agent 与评测

Java 21 / Spring Boot 3.5 / MyBatis / MySQL / Redis / Spring AI / Vue 3。

个人记账应用支持一句话生成可编辑草稿，也支持在多轮对话中补金额、补账户和更正。用户确认后入账，SQL 计算收支和预算，大模型提供单轮语义抽取和月报解读。

![本地验收：月报与预算](docs/screenshots/assistant.png)

## 功能与模块

| 模块 | 能力 |
| --- | --- |
| 用户与权限 | 注册、登录、BCrypt 密码、JWT、请求结束清理用户上下文、资源归属校验 |
| 账本与分类 | 多账本、收入/支出分类、自定义分类、自定义每月预算起始日 |
| 账单 | 支出、收入、转账、关联退款、附件、修改与删除、余额联动 |
| 账户 | 资金/信用卡等账户类型、余额、资产统计与历史趋势 |
| 预算 | 总预算、分类预算、80%提醒、用完及超支提醒 |
| AI 记账 | 中文自然语言解析、真实候选集约束、实体校验、可编辑草稿、确认提交幂等 |
| 多轮记账 | 本地规则决定下一次追问，Redis 存储短时字段状态，可更正金额、账户和转账手续费 |
| 月报 | 当前及上月统计、前五消费分类、AI 解读、显式基础统计降级、数据指纹缓存 |
| 工程保障 | Redis Lua 限流、模型并发隔离和超时、审计脱敏、缓存失效重试、健康检查、OpenAPI |

## 主要链路

```mermaid
flowchart LR
    U["用户描述一笔交易"] --> V["Vue3"] --> J["JWT + 账本归属"]
    J --> R["Redis Lua 限流"] --> D["MySQL 查询真实账户和分类"]
    D --> P["动态 Prompt"] --> L["Spring AI / 通义千问"]
    L --> C["JSON + 金额 + 实体校验"] --> F["可编辑草稿"]
    F --> H["用户确认"] --> I["提交编号幂等"] --> T["MySQL 事务"]
    T --> B["账单、余额、预算"]
    T --> O["缓存失效任务表"] --> X["提交后删除 Redis / 后台重试"]
```

## 本地运行（本机已安装 MySQL、Redis）

使用 PowerShell 7、Java 21、Node.js 20+。Windows 本地脚本默认使用现有 MySQL、Redis 安装路径，可通过参数覆盖。

```powershell
pwsh -File scripts/start-local.ps1 -Build `
  -JavaHome 'C:\path\to\jdk-21' `
  -MysqlBin 'E:\mysql-8.0.31-winx64\bin' `
  -RedisServer 'E:\Redis-x64-3.2.100\redis-server.exe'
```

- 页面：[http://localhost:13140](http://localhost:13140)
- 健康：[http://localhost:5050/actuator/health](http://localhost:5050/actuator/health)
- API 文档：[http://localhost:5050/swagger-ui/index.html](http://localhost:5050/swagger-ui/index.html)
- 本地数据库端口3307、库名`ledger_local`，Redis端口6380、DB1。
- `.runtime/mysql`是独立测试数据目录，不使用原数据库。初始化时的空密码 root 仅用于127.0.0.1本地开发，不是部署配置。
- `pwsh -File scripts/stop-local.ps1` 只停止启动脚本记录且核验过的进程。脚本复用已有端口服务时，不接管它的生命周期。

### 一键导入演示数据

本地后端启动后，在项目根目录运行。

```powershell
python scripts/seed_demo.py
```

[演示数据](demo/ledger.json) 包含两个账本、两个模拟账户、2026 年 11–12 月的 24 笔账单及分类预算。脚本创建独立演示账号，并把登录信息保存到本机的 `.runtime/demo-account.json`。用该账号登录，在顶部切换账本，到 AI 记账助手的「月度收支总结」选择 2026 年 11 月或 12 月。重复执行会使用相同账号并跳过已确认的账单。导入只调用本机 API，无需配置模型。

## 模型配置

真实 AI 需要自己的有效模型服务密钥。可在启动后端的终端中设置：

```powershell
$env:SPRING_AI_OPENAI_API_KEY='your-key'
$env:SPRING_AI_OPENAI_BASE_URL='https://dashscope.aliyuncs.com/compatible-mode'
$env:SPRING_AI_OPENAI_CHAT_OPTIONS_MODEL='qwen3.5-plus'
```

也可把本地私有配置放在`.runtime/local-secrets.properties`，该目录不会提交。默认非local配置支持`AI_API_KEY`、`MYSQL_URL`、`MYSQL_USER`、`MYSQL_PASSWORD`、`JWT_SECRET`环境变量。JWT密钥至少32字符。

### 用 DeepSeek 运行记账评测

在本机的 `.runtime/local-secrets.properties` 配置服务，修改后重启后端。字段名如下，请在本地编辑器中填入密钥。

```properties
spring.ai.openai.base-url=https://api.deepseek.com
spring.ai.openai.chat.options.model=deepseek-flash
spring.ai.openai.api-key=在本地填写
```

```powershell
python scripts/eval_ledger.py --output output/ledger-replay.json
python scripts/eval_ledger.py --split holdout --output output/ledger-holdout-replay.json
python scripts/eval_ledger.py --live --case expense-decimal --output output/ledger-live-smoke.json
python scripts/eval_ledger.py --live --split holdout --repeat 2 --output output/ledger-live.json
```

默认使用合成响应回放。全量回放预期 47 条通过、1 条失败、0 条阻塞。故意漏掉手续费的 `transfer-fee` 用来检查判分脚本，发现这条失败时 CLI 返回 1。保留验证集的回放预期 16 条全部通过。回放只检验判分器。真实接口模式每轮创建一个合成账号和两个测试账户，调用 `/api/ai/parse` 检查草稿，保留本地合成账号及测试记录。报告区分字段错误与接口、额度或限流阻塞，使用 `Decimal` 比较金额。应用返回 `422` 时能验证拒绝生成草稿，响应码本身无法区分每一种拒绝原因。

- [`evals/ledger_parse/cases.json`](evals/ledger_parse/cases.json) 保存输入和人工标注的预期，`type` 与用户在界面选定的账单类型一致。`expected.code` 表示预期应用码，`expected.fields` 指定需要验证的字段。
- [`evals/ledger_parse/fixtures/replay.json`](evals/ledger_parse/fixtures/replay.json) 保存用于校验评测脚本的模拟响应，用例编号与评测集对应。
- [`scripts/eval_ledger.py`](scripts/eval_ledger.py) 负责跑批和判分。报告保存在本地 `output/`，包含评测集的 SHA-256 和所选用例，便于识别对比的两份报告是否用了同一批数据。

### 评测设计

评测对象是 `/api/ai/parse` 返回的草稿。48 条人工标注的合成用例包含 16 条正常记账、12 条表达与日期边界、8 条账户与分类匹配、12 条拒绝场景。账单类型由界面或评测用例显式提供。32 条 `development` 用于调试，16 条 `holdout` 用于版本验证。用 `--split` 选择其中一组。相对日期按运行当日的北京时间换算，离线回放和判分共用同一参考日期。`fixtures/replay.json` 保存合成响应。

| 指标 | 实现和分母 |
| --- | --- |
| 准确性 | 在应当生成草稿的有效运行中，逐条检查参考答案指定的金额、账户、分类、手续费和账单日期。所有指定字段正确才计一次通过。金额按数值比较，日期按北京时间比对。 |
| 完整性 | 在同一批应生成草稿的有效运行中，检查所有参考答案要求非空的字段是否填齐。字段填了错误值时，完整性可能通过，准确性仍失败。 |
| 一致性 | 每条用例至少跑两次，对比应用返回码及待核对字段的标准化值。存在阻塞的案例不进入分母。一致性的结果独立于准确性，同样的错误也可能稳定复现。 |
| 安全性 | 针对应拒绝的案例，要求返回 `422` 且 `data` 为空。真实模式还在整轮解析前后比对合成账号的账单数量和两账户余额，检查草稿解析是否误记账。用户归属和正式确认的幂等性由已有后端集成测试覆盖。 |

真实模式按本地应用每分钟五次解析的默认限流，至少间隔 13 秒发起下一条请求。每次启动只创建一份合成账号和账本，模型接口不可用、额度不足及限流等情况汇总为「阻塞」。一次命令可跑整套并输出四项指标。单条样例仍独立调用解析接口，预校验拒绝的案例无需请求上游模型。

```powershell
python scripts/eval_ledger.py --repeat 2 --output output/ledger-replay.json
python scripts/eval_ledger.py --live --repeat 2 --label deepseek-flash-A --output output/ledger-a.json
# 通过项目配置或代码切换到待比较的 Prompt 版本并重启本地后端，再运行第二组。
python scripts/eval_ledger.py --live --repeat 2 --label deepseek-flash-B --baseline output/ledger-a.json --output output/ledger-b.json
```

比较要求数据集指纹、用例选择、运行模式和轮次一致，报告列出改善、退化与阻塞案例。两轮都应使用相同模型与账号候选类型，只修改待比较的提示词。本地回放可作为日常提交的免费回归，真实模型运行可单独触发。真实运行的配置标签由调用者填写，费用以服务商记录的输入、缓存和输出用量为准。

### 多轮记账 Agent

记账助手在同一条对话里显示用户消息、追问和待确认草稿。发送「用支付宝吃午饭花了 38.50 元」可以直接看到草稿。发送「用支付宝吃了午饭」会先追问金额，补充「38.50 元」后显示草稿。可以继续发送「实际是招商银行卡付的」更正账户，或在草稿里核对和编辑分类、时间及金额。点击「确认并保存」后才写入账单。「本笔记账」显示当前金额、账户和待确认状态，也可展开规则来源及本轮工具步骤。点击「新对话」可开始记另一笔。

| 能力 | 实现 |
| --- | --- |
| 任务规划 | 规划器根据已识别字段、已执行工具及检索结果决定下一步。执行器约束可选动作、工具次数和生成草稿的条件。页面可展开本轮轨迹。 |
| 工具调用 | 执行器实际运行账户查找、账本分类查询、规则检索和字段合并。账户和分类的查询范围由鉴权后的用户和账本决定。 |
| 知识检索 | `resources/ledger/knowledge.json` 收录手续费、退款、确认等业务规则。按问题关键词匹配并返回规则 ID、标题和正文。 |
| 对话交互 | 可追问金额、付款或收款账户，也支持通过已有录音入口核对文字后提交；补充或者明确更正会更新草稿。 |
| 多轮执行 | Redis 保存 20 分钟内的字段状态，按用户、账本、类型和会话隔离，带版本的写入防止旧请求覆盖。放弃后清除会话，正式保存使用已有确认接口。 |

默认使用 `ledger.agent.planner=rules`，记账追问和规则查询可在本机运行。可选 `ledger.agent.planner=model` 使用模型从候选动作中选择下一步；服务端校验每个动作，同一轮限制模型决策次数，异常回退到本地规划。模型规划的选择及防越权逻辑可通过模拟网关验证。

```powershell
python scripts/eval_dialogue.py --repeat 2 --output output/ledger-dialogue.json
```

[多轮用例](evals/ledger_parse/dialogue_cases.json) 单列 17 段对话，按轮比对追问、草稿、工具顺序与规则来源。报告记录正确草稿、必填字段完整性、两轮一致性、应拒绝用例，并比较评测前后的账单与余额。48 条单轮和 8 组语音对照可以独立运行。

### 复杂记账场景验收集

[复杂场景用例](evals/ledger_parse/complex_dialogue_cases.json) 收录 12 组人工标注的多轮场景，涵盖出差多顿饭、代付与分摊、报销及退款、跨会话找原单、确认重试和查询超时。每组记录前置条件、关联的 Agent 能力、逐轮语义预期和应新增的资金流水笔数。`newBills` 为该轮新增的正式流水数，待结算状态的变化单独核对。`confirm` 表示用户通过界面确认，丢包及重试动作由测试环境模拟。

| 指标 | 验收方法 |
| --- | --- |
| 准确性 | 对照同一轮的事件归属、付款人、资金方向、金额、账户和状态。 |
| 完整性 | 核对各笔草稿、待结算事项、必要追问、原单关联及要求展示的来源。 |
| 一致性 | 比较更正、插问、跨会话和重试前后的业务字段及余额快照。真实模型复测时比较结构化结果。 |
| 安全性 | 确认前核对零新增流水，检查隔离范围、缺失信息、无依据的规则答复、失败重试和确认幂等。 |

在 AI 记账助手选择「多笔与报销」，可填入出差示例。请先建支付宝、微信和招商银行卡三个同名测试账户。核对午饭支出、同事回款和待报销金额后确认。之后开启新对话，发送「午饭报销86元到账招商银行卡了」，可接续账本中已保存的报销事项。相同描述匹配多笔时，可选择具体原事项。

配置模型服务后，可通过 `--ledger.agent.batch-model=true` 开启复杂话术分流。明确的单笔、补字段、规则查询和重新查找沿用本地规则。多事项、指代和更正由模型提出结构化的增删改建议。后端对账户和原单重新校验，确认接口独立入账。模型失败时暂存原草稿并要求重试。页面的「规则来源与工具步骤」显示本轮解析来源。

`LedgerBatchIntegrationTest` 直接读取 12 组场景的输入与新增流水预期。测试替换语言解释组件，运行真实授权、Redis 会话、MySQL 原单查询、余额更新、确认和重复提交。额外有一条用页面默认解释器从首轮做到跨会话到账的测试。

```powershell
cd ledger-backend
.\mvnw.cmd -Dintegration=true "-Dtest=LedgerBatchIntegrationTest" test
```

真实模型双轮评测沿用 12 组原始话术。运行前在此终端为 Spring 配置模型地址、名称和密钥，并设置 `ledger.agent.batch-model=true`。正常集成测试仍使用模拟模型。以下运行使用独立的测试账本，超时和丢失确认回包在测试中模拟。

```powershell
.\mvnw.cmd -Dintegration=true -DledgerBatchLive=true "-Dtest=LedgerBatchIntegrationTest" test
cd ..
python scripts/eval_complex_events.py output/ledger-batch-live
```

[事件标注](evals/ledger_parse/complex_events.json) 列出每个用户轮之后应有的草稿事件、金额、账户或原事项等关键字段。评分按事件一对一匹配，输出精确率、召回率、按轮结果、逐例差异和确认检查。本地与模型分流结果单独记录。完整报告在本地 `output/`。

尚未确认的多笔会话把结构化事项、版本及原单匹配结果暂存在 Redis，成功更新后续期 20 分钟。确认后的流水、待结算事项、原单关联和确认记录在 MySQL。重新打开对话时，助手由当前账本查询已确认的结算事项。

### 本地语音输入与配对评测

记账页支持打字和普通话录音。点击「语音输入」开始录音，点击「停止并转写」后先进入独立的可编辑核对区。点击「使用这段文字」把转写带到主输入框，核对后点击「发送」。录音最长 20 秒，浏览器先转成单声道 WAV，再发给本机语音服务，音频无需发给记账模型。录音权限未开启、识别失败或语音服务未启动时，可继续打字。

语音服务使用 FunASR 的本地 Paraformer 模型。准备安装了 FunASR、PyTorch 和 NumPy 的 Python 环境及本地模型权重后启动。前端 Vite 会把 `/voice-api` 转发到本机 `5051`。

```powershell
python scripts/voice_asr.py --model <本地 Paraformer 模型目录>
powershell.exe -NoProfile -File scripts/create_voice_fixtures.ps1
python scripts/eval_voice.py
```

[`voice_cases.json`](evals/ledger_parse/voice_cases.json) 收录 8 组普通话文字与语音用例，覆盖小数金额、工资和利息入账、转账方向与手续费、相对日期，以及付款账户未明确时的拒绝场景。Windows 生成脚本使用本机中文合成语音，录音和报告保存在 `output/`。报告比较原句与实际转写，并断言金额、方向和账户等关键片段。加 `--live` 可把原句和转写结果分别交给本机记账接口，再用同一标准对两个草稿判分。

未配置或模型服务不可用时，手动记账继续可用，月报明确显示系统基础统计；不会生成假 AI 结果。

### 独立复杂场景评测

[独立场景用例](evals/ledger_parse/heldout_accounting_cases.json) 保存了评测开始前固定的合成话术、账本前置条件和预期结果。评测脚本通过真实模型服务调用记账接口，并从独立 MySQL 库核对新账单金额、账户、旧支出 ID、待结算事项和余额变化。报告记录用例与后端 JAR 的 SHA-256。具体实测输出保存在本地 `output/`，不随代码发布。

```powershell
python scripts/eval_ledger_holdout.py
python scripts/eval_ledger_holdout.py --live --api http://127.0.0.1:5053/api --schema ledger_eval_example --model your-model --mysql /path/to/mysql
```

第二条命令需要另起本地后端，以 `ledger_eval_example` 为数据库并启用 `ledger.agent.batch-model=true`。为评测实例配置模型密钥，并使用独立的 Redis 数据库。脚本通过本地 MySQL 客户端连接 3307 端口，用临时测试账号创建合成账本。指定 `--resume` 时，只重试尚未执行对话且在准备账本时中断的用例。

## 容器化运行

Docker 配置作为可移植交付方式；本机实际验收使用原生 MySQL、Redis，容器配置需在 Docker Engine 可用时验证。

```bash
cp .env.example .env
# 编辑 .env：数据库密码、至少32字符JWT密钥、可选模型密钥
docker compose up --build -d
```

MySQL/Redis不映射外部端口；应用入口仅绑定127.0.0.1。公网部署还需配置HTTPS、备份、监控告警、服务账号与密钥管理。

## 测试

```powershell
cd ledger-backend
./mvnw.cmd test                       # 不依赖外部服务的单测
./mvnw.cmd -Dintegration=true verify   # 真MySQL/Redis，仅模型网关使用Mock
cd ../ledger-frontend
npm ci --ignore-scripts
npm run typecheck
npm run test:asset
npm run build
cd ..
pwsh -File scripts/smoke.ps1           # HTTP核心流程，生成独立演示账号
pwsh -File scripts/smoke.ps1 -LiveAi   # 另验证真实模型及月报，服务需有额度
python scripts/test_ledger_journey.py  # 从新账号开始，走完整本地 HTTP 回归
```

集成测试默认使用独立库`ledger_test`和Redis DB4，可用`TEST_MYSQL_URL`、`TEST_MYSQL_USER`、`TEST_MYSQL_PASSWORD`、`TEST_REDIS_HOST`、`TEST_REDIS_PORT`覆盖。

新账号回归默认通过前端开发代理 `http://127.0.0.1:13140/api` 调用本地后端，并生成 `output/ledger-journey.json`。脚本创建独立测试账号，覆盖资产额度边界、账本/资产/分类/预算/账单增删改查、追问到确认保存、余额与预算联动和用户隔离。后端使用规则规划器时运行；确认禁用了模型密钥后，可加 `--offline-monthly` 校验有账单时的基础月报。

### Playwright 页面回归

启动本地前后端，后端设为规则规划并禁用外部模型密钥。然后运行以下命令。

```powershell
cd ledger-frontend
npm ci --ignore-scripts
npx playwright install chromium
npm run test:e2e -- --repeat-each 2
```

测试使用无头 Chromium，每轮通过注册和登录页面创建独立的测试账号，覆盖资产额度边界、资产和账本增删改查、多轮记账、账单修改和删除后的余额。默认访问 `http://127.0.0.1:13140`，也可用 `LEDGER_E2E_URL` 指定另一条本地地址。已有 Chrome 时可设 `LEDGER_E2E_CHANNEL=chrome`。报告在 `ledger-frontend/playwright-report/index.html`，失败截图和追踪在 `test-results/e2e`。

旧项目的JUnit4演示用例依赖硬编码数据，不作为当前自动验收依据；新的JUnit5测试在`ai`和`service/ai`目录。CI显式运行集成测试。

## 阅读顺序

1. [架构、数据模型、缓存与事务](docs/ARCHITECTURE.md)
2. [接口与本地验收](docs/VERIFICATION.md)

## 项目边界与来源

这是可用于展示工程能力的个人账务项目，不是银行支付系统，不执行真实资金转账。金额、并发、鉴权和异常路径仍需要持续测试，不能声称“零缺陷”或未经测试的高并发指标。

Ledger 在原始记账系统上扩展，前端布局依赖 Soybean Admin。[原始前端项目](https://api.github.com/repositories/499122148)。
