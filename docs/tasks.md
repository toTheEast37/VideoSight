# 开发任务与验证记录

## Agent 问答追踪验收（2026-12-10）

- 基于与远端 `dev@a1d54b0` 内容一致的 `f466c7a` 实现。覆盖 MVC 入口、雪花 ID、两轮节点、证据校验、模型调用及 UTF-8 JSONL 写入和按 ID 读回。
- `AgentTraceIntegrationTest` 以“星桥校验号”构造五窗口样例，使用真实问答编排与 OkHttp 客户端、可控的模型 HTTP 响应。目标窗口首轮第 5、补查加权第 4、重排第 1，最终引用 `ASR-4`。这次验证的是诊断信息能从落盘日志还原，模型质量仍以实际视频实测为准。
- 注入重排超时后，响应为 HTTP 200，同一 ID 下同时读到 `rerank/failed`、`supplement/fallback` 和最终 `supplement=FAILED`。引文编造用例在终审出现 `QUOTE_NOT_IN_SOURCE` 并返回 502。空问题返回 400 并带 ID。32 个请求由 4 个线程并发执行，ID 互不重复，工作线程原有 MDC 均恢复。
- 最终问答回归 11 项通过（追踪 4、AgentLoop 4、问答服务 3）。本环境完整构建尝试遇到 19 项既有 ASR/OCR/MinIO 回环网络测试在建立本机连接时报错。仅排除这 19 项后，Maven 离线 `verify` 汇报 107 项，其中 99 通过、8 项按原配置跳过，Spring Boot JAR 打包成功。可控测试的链路文件在 `target/trace-acceptance/agent-trace.jsonl`。

### 单次问答摘要与页面优化（2026-12-10）

- 在同一追踪分支增加 `diagnostics` 响应字段，后端按本次请求的事件聚合模型耗时、调用、用量覆盖、子问题状态、最终引用窗口的名次和失败原因。问答区域改为有状态的回答卡片、证据卡片及可折叠的诊断摘要，首屏资料库与上传面板同步调整留白和文字层级。
- 定向 Java 13 项通过。可控星桥样例实际返回 9 次模型调用，5 次报告完整用量、合计 85 Token；首轮第 5、补查第 4、重排第 1。覆盖直接回答、无可用证据、补证超时、校验失败和并发请求 ID/MDC 隔离。模型数据来自测试替身，耗时和用量不可作为实际百炼服务指标。
- Node 页面/逻辑回归 25 项通过，其中新增 3 项覆盖诊断折叠状态、引用跳转、异常展示、上次摘要清除和未知用量。Edge 自动化进程在此环境启动时关闭，本地窗口预览授权超时，未完成真实浏览器视觉及窄屏检查。可控样例的独立预览位于 `target/trace-acceptance/qa-preview.html`。
- 排除先前确认的 19 项回环网络受限测试后，Maven 离线 `verify` 为 BUILD SUCCESS：109 项（101 通过、8 跳过），JAR 已打包。相关日志为 `diagnostics-test.log`、`diagnostics-js-test.log`、`diagnostics-verify.log`。

### 用户实测后的修正与待办（2026-12-10）

- 真实问答通过 Trace ID 定位到生成回答阶段约 10 秒超时，原因是 OkHttp 默认读取超时先于整体调用超时生效。统一连接、读取、写入及整体调用超时，最终默认 120 秒；页面整体等待上限调整为 60 分钟。真实模型长调用仍待复测。
- 诊断卡片、最慢调用和异常提示优先显示真实子问题文本。规划完成后即使 HTTP 失败也保留已规划的问题及未完成状态，不把未完成问题计入补证，也不声称已有最终引用。默认追踪日志仍不写问题正文。
- 最终回归：Node 全部 25 项通过；Java 排除三类已知回环受限的 ASR/OCR 测试后，111 项中 102 通过、8 跳过，既有 MinIO 真实回环请求 1 项因当前环境无法建立连接而出错，无断言失败。新增的首轮超时仍返回所有规划问题且不泄露到默认日志的用例通过。随后跳过测试重新打包成功；CI 已加入问答前端检查。
- 后续独立任务：上传与解析能力提示不一致（2 GiB 上传、256 MiB/30 分钟解析默认值）；更长视频的堆内存、临时文件和解析耗时实测；ASR/云端 OCR 用量持久化与按模型区分输入输出 Token；长视频问答召回、截断与补证效果评测；长时间问答的实时进度及整体时间预算。当前不能据此认定长视频存在 OOM。

## 当前状态

- 2026-12-10：单视频 Agent 问答提供雪花 ID 与本地逐节点追踪，以及随响应返回的关键数据摘要；页面可展开查看本次问答耗时、补证、证据排名和异常。
- 2026-12-08：四类定时任务统一交给独立的业务线程池，Spring Task 的一个线程负责触发和提交。
- 2026-12-04：单实例上传改用 3 个固定锁槽位。同一视频的连续三个分片可同时写对象存储，同一片重传、合并和清理的并发验证见下节。

- 2026-12-04：解析消费线程数配置化（默认 4，消费批大小仍为 1），35 项定向回归全部通过；尚未进行真实服务吞吐压测。
- 2026-12-03：定时任务线程池改造已实现，新增 6 项并发及容器测试通过；19 项回环网络测试已由用户在普通 PowerShell 补测通过，Java 分批合计 101 项通过、8 项默认跳过，详见下节。
- 当前成果：上传、视频文字解析与后台可靠性已有真实服务证据。2026-11-23 接入 MySQL 片段向量与单视频问答，2026-11-24 完成同一视频的子问题拆解、审查与单轮补证。
- 当前范围：本地单人、单后端实例，支持上传、文字解析和基于当前视频原文的单轮问答。整段字幕总结、跨视频检索和多轮记忆继续暂缓。
- 最新确认：画面识别默认用 Tesseract，百炼 `qwen3.5-ocr` 保留为显式配置的备选。沿用 FFmpeg 抽帧与 RocketMQ 派发。
- 验证状态：11 月 19 日默认 Java 构建 83 项通过、7 跳过，真实 MySQL 合表迁移与浏览器停机排队/恢复通过。11 月 17 日另有 Node 21 项、显式真实媒体工具 6 项及真实短视频 ASR 证据；当日验证付费 ASR 共两次，11 月 19 日合表验证未新增模型调用。
- Git 操作：2026-11-19 的解析功能分支为 `codex/video-parsing`，保留既有历史。问答功能按用户授权提交至功能分支并向 `dev` 提 PR，由用户合并。
- 技术落地：MySQL 保存上传记录、解析事实和派生向量。MinIO 保存原视频和识别输入，Redis 保存临时上传进度。V3 合并解析派发状态，V4 只新增问答向量表。
- 页面名称仍为 VideoSight，保留现有上传及历史资产标识。开发暂用参数与当前方案分别由 requirements-v0.1.md、technical-notes.md 维护。
- 2026-11-23 先完成固定语料对照，再将加权召回接入实际资产。正式路径在 Java 中计算相似度，使用现有 MySQL。

## 定时调度与业务执行隔离（2026-12-08）

- 本轮基于 GitHub `dev` 的 [`2784b6b`](https://github.com/toTheEast37/VideoSight/commit/2784b6b80435597ad46b05044cb1e692b37b1c75)，也是上次发布 PR 的源提交。上次发布将双池、CAS 去重和并发改动从 `dev` 带到 `main`，本轮继续把 MinIO 清理移入业务池，并将调度池和业务池调整为 1 和 4 个线程。[发布 PR #11](https://github.com/toTheEast37/VideoSight/pull/11)
- 最初的线程池改动在 PR #8 合入 `dev`，当时业务池只执行三类解析定时任务，MinIO 清理仍在调度线程同步运行。[线程池 PR #8](https://github.com/toTheEast37/VideoSight/pull/8)
- 线程池配置和 MinIO 清理的 `fixedDelay` 计时方式见 [技术记录](technical-notes.md#spring-task-定时任务线程池)。

| 验收 | 自动化用例 |
| --- | --- |
| 四类任务在业务池运行，清理阻塞期间其他任务继续执行 | `ScheduledTaskContextTest` 加载生产调度配置，用仓储替身阻塞真实 `UploadService.cleanupExpired()` 入口，核对四类任务的线程名和两个线程池配置。 |
| 同类型任务排队、运行时均去重 | `ScheduledTasksTest` 先占用四个工作线程，逐类重复触发并核对队列每次只新增一项。四类任务都开始运行后再次重复触发，队列保持为空。 |
| 异常、拒绝与关闭时释放标记 | `ScheduledTasksTest` 对四类任务注入异常和饱和拒绝，验证后续可再次提交。正常关闭处理已接收任务并停止接单。关闭线程被中断时，核对四个排队任务取消，标记清空，且保留关闭线程的中断状态。 |
| 仅启用上传时仍触发清理 | `ScheduledTaskContextTest` 在解析关闭、解析定时组件及业务 Bean 均未注册时，验证清理在业务线程执行并可再次触发。 |

- Java 全量 `clean verify` 构建成功并生成 Spring Boot JAR。122 项中 114 项通过、8 项按配置跳过，0 失败、0 错误。定时任务 7 项全部通过，其中容器测试 2 项。日志见 `work/scheduled-task-isolation-verify.log`。
- `node --test src/test/js/parse-core.test.mjs src/test/js/upload-core.test.mjs` 共 22 项全部通过。
- 清理阻塞用例使用仓储替身和真实 Spring 调度。默认跳过的是 6 项真实媒体工具测试、1 项真实 Redis 测试和 1 项真实 MySQL 测试。真实 MinIO、RocketMQ 服务的阻塞及关闭行为未实测。

## 单实例上传分片并发（2026-12-04）

- 后续简化：移除第三把确认锁，保留会话读写锁与分片互斥锁。MySQL 条件更新和 Redis Lua 分别保留较晚的截止时间。定向 Java 回归 40 项通过，含新增的乱序续期数据库用例。此次排除先前受环境限制的 MinIO 回环用例；另行运行真实 Redis 集成用例遇到 `RedisConnectionFailureException`，新增 Lua 逻辑仍待真实服务验证。
- 源码基线为 GitHub `dev` 合入 PR #9 的 `f79db17`。GitHub 比对显示本地 `01fa8ac` 与该提交之间仅有一次合并提交，文件差异为空。
- `UploadWorkflowTest` 的 15 项均通过，含 3 项新增并发用例：用闩锁让连续三个分片同时停在对象写入处，验证合并等待、内容正确且重新创建服务后能读到资产；并发提交同序号不同内容时保留先写入的对象，同内容重试只写一次；清理跳过正在写入的会话，模拟续期后保留分片，最终过期后删除。
- 上述工作流使用 H2、内存对象存储与可控进度存储，覆盖锁的交错顺序。上传相关 Java 回归共 40 项，39 项通过；MinIO SDK 的 HTTP 范围读取用例因环境禁止回环连接而未通过。前端 `node --test src/test/js/upload-core.test.mjs` 13 项通过。本轮未测真实 MinIO、Redis、MySQL 吞吐。

## RocketMQ 解析消费并发（2026-12-04）

- 实现：`app.parse.consume-thread-count` 默认 4，取值范围 1–64，重启生效。最小和最大消费线程均使用该值，批大小固定 1；状态机、数据库迁移、心跳、定时任务池及 MQ 成功/重投语义未改动。
- 本轮以 GitHub `dev` 的 `062c488` 为基线，在独立目录复原并核对变更文件 Git blob 摘要后实施。未提交或推送。
- 自动化：新增 `RocketMqParseTransportTest` 7 项（默认、合法覆盖、非法输入与实际 SDK 设置）；新增 1 项并发工作流测试，使用 H2/MyBatis-Plus/Flyway 真实仓储与受控识别替身，两个同主任务 ASR/OCR 同时处于 RUNNING，运行中重复投递 ASR 不再调用识别，结束后重新创建读取服务验证持久化文字及 SUCCEEDED 状态。
- 实际定向回归共 35 项，0 失败、0 错误、0 跳过，BUILD SUCCESS。包含装配 7 项、解析工作流 6 项、解析仓储 16 项、定时任务 5 项与容器 1 项。日志 `work/parse-consumer-concurrency-test.log`。未启动真实 Broker、MinIO 或外部识别服务，也未做吞吐压测；不能据此断言 4 线程是最优值或吞吐提升 4 倍。

实际验证命令：

```powershell
$agent = "$HOME\.m2\repository\org\mockito\mockito-core\5.17.0\mockito-core-5.17.0.jar"
.\mvnw.cmd --offline --batch-mode "-DargLine=-javaagent:$agent" '-Dtest=RocketMqParseTransportTest,ParseWorkflowTest,ParseRepositoryTest,ParseScheduledTasksTest,ScheduledTaskContextTest' test
```

## Spring Task 调度线程池改造（2026-12-03）

- 当时的方案为 Spring Task 调度池 2 线程直接执行上传清理，解析消息派发、恢复扫描和 MQ 连接检查由独立的 2/2 通用线程池执行。队列为容量 3 的 ArrayBlockingQueue，keepAlive 为 0 ms，拒绝策略为 AbortPolicy。三类解析任务各自通过 CAS 去重，保留原 fixedDelay 间隔并改为从调度方法返回时计时。
- 范围：只迁移三个定时入口。不修改 UploadService、本身的清理算法与清理字段、MQ 消费线程、解析心跳、状态机、事务及数据库迁移文件。批量删除和清理租约继续作为独立后续任务。
- 实际工作区：原本地 dev（adae469）未修改；其 .git 无法创建 index.lock，本机 GitHub 代理连接失败。最初检出本地记录 origin/dev（918c122）后，通过 GitHub 只读接口确认远端 dev 为 6119d0a（PR #6 合并提交），领先本地旧引用 3 个提交；比较远端 6119d0a 与本机已有 d6612d5，确认仅相差合并提交、文件差异为零。通过本地 Git bundle 从 d6612d5 建立独立 `work/scheduled-task-pool-current-dev` 的 `codex/scheduled-task-pool` 分支，在完全相同的最新版源码上实现并重新测试；保留新版 localOcrProfile 恢复规则。未取得实际远端合并提交对象，未暂存、提交或推送，原工作区与原 AgentLoop 分支未修改。以下仅记录最新版验证结果。

| 验收 | 实际结果与证据 |
| --- | --- |
| 调度与执行隔离、Bean 配置 | `ScheduledTaskContextTest` 使用真实 Spring Task 自动配置和生产 application.yaml，借助可控仓储阻塞实际 UploadService 清理入口。在清理未返回时三个独立定时入口均进入业务线程，核对线程前缀、调度池 2 线程、通用池 2/2/0、ArrayBlockingQueue 与 AbortPolicy、原有 applicationTaskExecutor 未受影响，容器关闭后两个池均停止。 |
| 有界队列、等待/执行去重和并行 | `ParseScheduledTasksTest` 先让两类任务同时占住工作线程，再提交第三类至队列；反复触发 20 轮仍只有一项排队，两个正在运行的任务各一次；释放后各类均可再次执行。另直接验证初始队列容量 3。 |
| 拒绝、异常与关闭 | 填满 2 个线程及 3 个队列位置，三个任务都被拒绝且不在提交线程运行；释放后均可以重新提交。分别注入三类业务运行异常，下一轮均成功执行。关闭时已接受任务正常 drain、后续提交被阻止；关闭线程被中断时剩余排队任务取消，工作线程可响应中断，关闭线程中断状态保留。 |
| 新增调度测试 | 最新版全量测试中两个测试类共 6 项通过、0 失败/错误/跳过，完整日志 `work/scheduled-task-verify.log`。 |
| 完整 Java 测试尝试 | `clean verify` 实际运行 109 项：82 通过、19 错误、8 默认跳过，零断言失败。`DashScopeAsrClientTest` 4 项、`DashScopeOcrClientTest` 3 项、`HttpAsrClientTest` 11 项及 `MinioUploadObjectStoreTest.sdkActuallySendsTheBytesAndDigestAndReadsRanges` 1 项在本地 HTTP 服务创建/连接时均遇到 Unable to establish loopback connection / Permission denied: connect；该轮未通过，后续单独补测通过。完整日志 `work/scheduled-task-verify.log`。 |
| 排除受限网络用例后的构建 | 只排除上述 19 项后 verify 为 BUILD SUCCESS（90 项：82 通过、8 默认跳过、零失败/错误），Spring Boot JAR 打包成功。包括 UploadWorkflowTest 12 项、ParseWorkflowTest 5 项、ParseRepositoryTest 16 项、UploadRepositoryTest 5 项、VideoContentControllerTest 8 项、VideoQaServiceTest 3 项、VideoAgentLoopTest 4 项、新增调度测试 6 项。日志 `work/scheduled-task-verify-no-loopback.log`。 |
| 回环故障定位与补测（用户终端） | 最小探针 `work/LoopbackProbe.java` 在受限执行环境中可绑定端口但 Java IPv4/IPv6 与 PowerShell 原生 TCP connect 被拒（Windows 10013），NIO Selector 与 JDK HttpServer 初始化失败；用户在自己的普通 PowerShell 中运行同一探针，四项全部 PASS。未修改系统防火墙或生产代码。随后用户补跑原先受限的 19 项，19 通过、0 失败/错误/跳过，BUILD SUCCESS（6.948 秒，2026-12-03 21:22:31 +08:00）。已核对 `work/scheduled-task-loopback-retest.log` 与四份 Surefire XML 报告。OpenJDK CDS 警告经 PowerShell stderr 转成 NativeCommandError 展示，不影响测试结果。 |
| Java 累计验收 | 同一版本分两批覆盖整个 109 项测试集合：排除网络用例的 90 项中 82 通过、8 默认跳过；19 项在用户终端单独补测全部通过。累计 101 通过、8 默认跳过、0 未解决失败/错误。不是一次 clean verify 全量通过。 |
| 前端回归 | `node --test src/test/js/parse-core.test.mjs src/test/js/upload-core.test.mjs` 对应 22 项全部通过，日志 `work/scheduled-task-node.log`。 |

实际 Maven 命令（在最新版独立检出目录运行；先前本机测试 JVM 的动态 Mockito attach 命名管道被拒绝，改为通过命令行预加载项目实际依赖的 Mockito 5.17.0 agent，不改变生产或 Maven 项目配置）：

```powershell
$agent = "$HOME\.m2\repository\org\mockito\mockito-core\5.17.0\mockito-core-5.17.0.jar"
.\mvnw.cmd --offline --batch-mode "-DargLine=-javaagent:$agent" clean verify
.\mvnw.cmd --offline --batch-mode "-DargLine=-javaagent:$agent" '-Dtest=*Test,!DashScopeAsrClientTest,!DashScopeOcrClientTest,!HttpAsrClientTest,!MinioUploadObjectStoreTest#sdkActuallySendsTheBytesAndDigestAndReadsRanges' verify
```

用户在普通 PowerShell 中补测的实际命令（位于同一独立检出目录）：

```powershell
java work\LoopbackProbe.java
.\mvnw.cmd --offline --batch-mode '-Dtest=DashScopeAsrClientTest,DashScopeOcrClientTest,HttpAsrClientTest,MinioUploadObjectStoreTest#sdkActuallySendsTheBytesAndDigestAndReadsRanges' test 2>&1 | Tee-Object -FilePath work/scheduled-task-loopback-retest.log
```

限制：8 项默认跳过为真实媒体工具 6 项、Redis 1 项和 MySQL 1 项；本轮未启动真实 MySQL、Redis、MinIO、RocketMQ 或调用付费 ASR、问答服务，未做真实负载吞吐与关机超时外部 IO 验证。隔离结论来自真实 Spring 调度与可控阻塞，不能等同真实 MinIO 长时间压测。原回环网络受限的 19 项已由用户在具备回环连接权限的普通 PowerShell 补测完成；受限执行环境本身未解除权限限制。

并发审查：三个标记均在提交前占用；执行 finally、提交拒绝、提交时其他异常和 shutdownNow 退回的等待任务各有释放路径；连接检查只在工作线程取得原 synchronized 锁。没有 CallerRunsPolicy、Future.get、额外自调度或新的数据库持久化；队列与标记是进程内状态，不代替 parse_unit 的持久化与恢复。原业务类仅移走定时注解，其他原逻辑（包括最新 localOcrProfile 恢复参数）保持不变。

## 单视频 AgentLoop（2026-11-24）

- 确认 PR #5 已合入 `dev`，以远端合并提交 `918c122` 为基线。资料库的提问表单使用 AgentLoop，原单轮接口保留。
- 与上轮相同的 8.189 秒本机合成测试视频复用真实 ASR/OCR 结果、MySQL 片段向量和 MinIO 原视频。实际百炼规划三个子问题，语音题和画面题首轮形成有依据的结论。未提及的火星探测器年份走实际加权召回和百炼 Rerank，一轮补查仍不足，页面按子问题标出。
- Edge 逐条比对 ASR/OCR 原文、时刻和播放跳转。连续提交只发一条 Agent 请求。1440px 与 390px 页面无横向溢出，未发现 JavaScript 异常。原 `/ask` 接口也完成一次真实问答。逐项结果保存在 `work/agent/browser-receipt.json`。
- Java 全量验证 96 项，89 通过、7 跳过，包含显式启用的 MySQL 独立库检查。新增三项可控用例覆盖多窗口时通过一次重排找回首轮漏掉的片段、缺证据后的停止条件、重排失败保留首轮结论和拒绝虚构引用。原有 Node 前端回归 21 项通过。
- 本次真实短视频只覆盖一个检索窗口。多窗口重排提升在可控用例中验证，长视频的召回质量仍待实测。

### Critic 字段名审查回归（2026-11-24）

- 复用同一条 4 分 24.064 秒的本机合成课程视频、同一解析任务及最初的自然问法。已保存的五段 ASR 和五个 OCR 采样来自真实解析。
- 修复前，首轮候选只指向交接回单，草稿和 Critic 都判为已回答。修复后，草稿仍判已回答，Critic 保留原问的字段名要求并改判证据不足，使用包含「交接回单」的查询补查一次。`04:00` 的正确窗口首轮加权第 5、补查加权第 4、Rerank 第 1。终审返回已回答，引用 `ASR-4` 中的「星桥校验号」。
- 同视频两组首轮对照通过。直接问交接回单中的字段名，以及只问应到哪一节看，均在首轮回答完整，重排调用数为 0。
- `VideoAgentLoopTest` 与 `VideoQaServiceTest` 共 6 项通过。长视频回归使用独立的本机验收应用与已保存解析结果，轨迹保存在 `work/loop-study/critic-fixed-*.json`。实测证据限于该样片和问法。

### OCR 检索文本清洗与抽帧核对（2026-11-24）

- 同一条长样片发现空行、换行差异和「爹查路径」等误识字。首版清洗调整格式，保留误识字并继续引用已保存的原文与时间。
- 对同一解析任务的五个窗口分别用原始和清洗版输入生成真实百炼向量。五道固定问题共享同一批问题向量，以现有 Java 加权算法排序。五道题的完整排名一致，Hit@1 和 Hit@3 均为 4/5。原问的正确证据两组都排第 5。窗口输入合计由 519 字符减至 486 字符，复核候选原文及时间一致。对照证据位于 `work/loop-study/ocr-study-raw.json` 和 `ocr-study-clean.json`。
- 按长样片验收用的 60 秒间隔重现旧页。FFprobe 显示旧页末帧 239.863965 秒，新页首帧 240.063965 秒，240.000 秒抽样点仍是旧页。复核 240.200 秒和默认 5 秒间隔的 245 秒截图，均识别到「星桥校验号」。抽帧定位与格式清洗分别验收，采样规则沿用现有配置。
- `VideoQaServiceTest` 和 `VideoAgentLoopTest` 共 7 项通过。新增检查覆盖清洗文本进入向量化与重排、引用原文和时间保持一致。

### 百炼 OCR 接入与长样片回归（2026-11-24）

- 使用同一条 264.064 秒样片，核对原视频摘要，复用原来五段 ASR。独立验收使用实际 FFmpeg、生产解析 Worker、百炼 `qwen3.5-ocr` 和 Embedding、同一套 Java 加权召回。使用隔离 H2 库和内存对象存储，在进程内交付工作消息。
- 五张采样图均成功保存并从新建仓储会话重读。02:00 的转录从「爹查路径」纠正为「检查路径」。实际单轮问答引用 02:00 的 `OCR-2` 原文「检查路径和读取权限」。库中记录了两组输入对应的 10 条片段向量。
- 五道原对照题共用问题向量。Top 3 命中均为 4/5，Top 1 由 4/5 变为 3/5，临时副本和读取权限题从第 1 名变为第 2 名。自然问法的正确窗口两组均第 5。新增的「画面上哪里写着检查路径和读取权限」两组均第 1，改进体现在原文证据。该样片上未观察到前三召回提升。
- 按 60 秒和默认 5 秒间隔分别实测 04:00，两次都读到上一页「恢复验收答疑」。FFprobe 显示换页首帧为 240.063965 秒，独立抽取 240.2 秒和默认 5 秒间隔的 04:05，均读出「星桥校验号」。抽帧规则保持原有行为。
- Java 全量验证 101 项，93 通过、8 条显式集成检查跳过。按百炼 Base64 长度上限收紧输入后，最终版 OCR 适配器 3 项回归通过。Node 前端回归 22 项通过。
- 逐题排序、保存原文和边界检查见 `work/qwen-ocr-acceptance-mwugh04d/acceptance.log`。
- 默认恢复为 Tesseract，`app.parse.ocr-provider=qwen` 可显式启用百炼备选。配置选择、真实本地识别、模拟云端接口和两种 OCR 的过期恢复共 12 项 Java 回归通过，解析前端回归 9 项通过。验证日志位于 `work/ocr-provider-check-mwuh6ios/test.log`。

### 浏览器到 AgentLoop 收尾联调（2026-11-24）

- 使用当前工作区打包的应用，通过 Edge 页面重新上传同一条 264.064 秒合成样片。启用百炼 `qwen3.5-ocr`，沿用对照实验的 60 秒抽帧间隔。应用通过本机真实 RocketMQ 5.3.4、MinIO、Redis 和独立 MySQL 库完成解析，保存 5 段百炼 ASR 和 5 帧 OCR。连续点击开始解析只发出一次创建请求，刷新页面后仍可读取 02:00 的 OCR 原文。
- 首次解析有一段 ASR 响应中断，页面显示部分完成。通过页面确认后，同一任务仅重试该段并转为完成。MySQL 中只有该段切到第 1 代，其余 10 个单元仍为第 0 代。独立 RocketMQ 主题和消费者位点均为 12，积压为 0。
- 画面题被 Planner 拆成两个子问题，均首轮回答，状态为 `ANSWERED / NOT_NEEDED`。引用 `OCR-2`，点击后播放器位于 02:00。
- 原问「蓝盒归档的恢复验收结束时，讲者明确要求把哪个字段和原件比对？请给出字段名称。」首轮证据不足，经一次加权召回和百炼 Rerank 后答出「星桥校验号」，状态为 `ANSWERED / COMPLETED`。引用 `ASR-4`，点击后播放器位于 04:00。两道题的引文和时间均与已保存的识别结果一致，浏览器无脚本异常。
- 问答后在 MySQL 读到 5 条片段向量，均为 1024 维。本轮回执、数据库核对和队列位点保存在忽略目录 `work/closeout/`。真实效果覆盖这条样片及两道问法。
- Java `verify` 通过 96 项，含真实 MySQL 独立库检查，另有 7 项显式集成检查跳过。前端 Node 回归 22 项通过。

## 单视频单轮问答（2026-11-23）

- `POST /api/videos/{assetId}/ask` 从现有解析记录按视频范围查询，按需保存片段向量，并返回结构化回答及原文引用。刷新或重启后可再次使用已有识别结果和片段向量。
- 实际百炼连接验证 `qwen3.7-text-embedding-flash` 可用，初选的 `qwen3.5-flash` 返回工作空间模型额度错误，实际启用 `qwen-flash`。
- Java 全量验证共 93 项，86 通过、7 跳过，含显式启用的真实 MySQL 独立库验证。覆盖新增 V4、向量写入及重新连接读取、范围隔离、重复 OCR 与拒绝虚构引文。跳过的是 6 项显式媒体工具验证和 1 项 Redis 集成验证。原有前端回归 21 项通过。
- Edge 使用先前经过真实百炼 ASR 与 Tesseract OCR 的 8.189 秒本机合成视频，复用已存解析结果。语音题答出「消息队列」「数据库」，画面题引用课程主题，页面分别核对原文及 ASR/OCR 来源。将播放器移到约 3 秒，再点引用可回到源时间。火星探测器问题显示证据不足，每次双击提交只发送一次请求。
- 本机现有 MySQL 从 V3 升到 V4。重启应用后在 390px 的新浏览器中再次提问，读到同一视频的原解析任务，原文引用和跳转继续可用，MySQL 的 1024 维向量摘要保持一致。1440px 与 390px 页面未发现横向溢出或 JavaScript 异常。验证证据留在 `work/qa/`。本次只验收这一条短样例，真实长课件上的召回和回答质量留待更多数据验证。

## 视频片段召回实验（2026-11-23）

- 同一批 24 个约 60 秒的人工 ASR/OCR 模拟片段与 25 道题，人工标注证据 ID。23 题可答，其中 4 题需要两段证据，2 道无答案题只保留排名供检查。
- 百炼 `qwen3.7-text-embedding-flash` 返回 1024 维向量，实际使用 5 次请求，接口报告总计 3,985 token。随后 `--cached` 复跑，逐题报告与实时运行逐字节相同。

| 对照 | 方案 | Hit@3 | Recall@3 | MRR |
| --- | --- | --- | --- | --- |
| 固定原文向量 | RRF | 22/23 | 0.935 | 0.917 |
| 固定原文向量 | DOVideo 式加权 | 23/23 | 0.978 | 0.957 |
| 固定 RRF | 小标题 | 23/23 | 0.957 | 0.949 |
| 固定 RRF | 摘要＋关键词 | 22/23 | 0.957 | 0.917 |
| 固定 RRF | ASR/OCR 原文 | 22/23 | 0.935 | 0.917 |

`Hit@3` 统计前三出现至少一段正确证据的题数，`Recall@3` 对每道可答题计算找回的证据比例后取平均，MRR 衡量首条正确证据排得多靠前。

- Q09 的 `lease_token` SQL 只出现在 OCR。固定原文向量时，RRF 把正确片段排第 4，加权排第 1。
- Q20 同时问重复消费和旧执行者回写。固定 RRF 时，摘要＋关键词找回两段，小标题和原文各找回一段。小标题本轮首条命中更靠前，前 3 的证据覆盖与摘要＋关键词持平。
- 加权方案使用人工提供的查询词，小标题和摘要也来自人工固定样例。此结果用于比较本夹具上的检索行为，真实课程识别噪声、模型生成的摘要和自动提词效果仍待验证。前端上传与解析原有 21 项测试通过。

### 同一候选集的百炼重排

复用上轮 25 道题和向量缓存。每题固定使用 DOVideo 式加权的前 10 个候选，前 10 对可答题的证据覆盖率为 100%。核对确认重排前的前三逐题等于上一轮报告。真实调用 `qwen3.7-text-rerank` 25 次，接口共报告 20,824 token。

| 方案 | Hit@3 | Recall@3 | 首条命中 | P50 | P95 |
| --- | --- | --- | --- | --- | --- |
| 加权召回 | 23/23 | 97.8% | 21/23 | 0.818 ms | 1.154 ms |
| 同一候选集加重排 | 23/23 | 100% | 23/23 | 180.357 ms | 252.642 ms |

重排新增耗时 P50 为 179.203 ms、P95 为 251.696 ms。上述耗时从缓存向量就绪后计算，包含真实重排接口往返。Q01 和 Q13 的正确证据由第 2 升至第 1，Q20 的第二段证据由第 4 升至第 3。两道无答案题均返回候选，证据是否充足需另行判断。

对本次固定样例，重排增加的收益主要是证据完整性和首条命中。正式问答是否默认开启需要真实课程上的对照。已验证重复返回候选序号时终止运行且保留真实报告，以及原有离线回放报告逐字节一致。

### 全量 24 段与加权筛选的对照

同一轮重新测量三条路径。复用同一批 25 道题、24 段固定文本和缓存向量，每题向 `qwen3.7-text-rerank` 分别发送前 10 段与全部 24 段，共 50 次真实请求。核对确认加权前 10 个候选逐题与上轮相同，全量请求覆盖样例中的每个片段。

| 方案 | Hit@3 | Recall@3 | 首条命中 | P50 | P95 | 重排接口 token |
| --- | --- | --- | --- | --- | --- | --- |
| 加权召回 | 23/23 | 97.8% | 21/23 | 0.769 ms | 1.612 ms | 0 |
| 加权召回＋重排前 10 段 | 23/23 | 100% | 23/23 | 185.389 ms | 234.419 ms | 20,824 |
| 直接重排全部 24 段 | 23/23 | 100% | 23/23 | 200.037 ms | 249.543 ms | 50,178 |

全量重排与前 10 段重排的正确证据指标相同。两条路径都把 Q20 的第二段正确证据带进前三。全量请求的接口报告 token 为前 10 段的约 2.41 倍，中位耗时多约 15 ms。加权路径复用现有向量，未计在线问题向量化。这是固定模拟语料上的单次测量。逐题证据见 `work/retrieval-experiment/rerank-comparison.json`。

## 本轮提交与上传检查（2026-11-19）

- 审查当前可入库内容和本地/远程分支可达历史，排除只供本机使用的 Codex 树检查点；既有 9 条提交保持原样，不强制推送或改写其身份信息。
- 本机 dev 配置、媒体、便携工具、数据库快照、日志和构建产物保持忽略；文档中的真实任务 UUID 改为示例标记。新增提交使用仓库账号对应的 GitHub 隐私邮箱。
- 发布前前端检查 21 项通过；本次后端沿用同一代码版本的完整构建 83 项通过、7 项跳过证据。CI 已加入解析前端检查，与上传检查一并执行。
- 通过功能分支提交与推送，再创建面向 dev 的 Pull Request，云端检查结果以该 PR 为准。

## 合并解析派发表（2026-11-19）

- 已确认要求：独立 Outbox 没有其他业务使用时，将派发记录并入任务处理单元，保留 MQ 与异步恢复；补充迁移方法和面试讲解。代码检索确认调用方仅解析仓储、定时派发器及相关测试，没有其他接口使用。
- 实现：`ParseDispatchScheduler` 每轮扫描最多 20 个到期的 QUEUED 单元；`parse_unit` 新增 `dispatch_attempts / next_dispatch_at / dispatched_at`。创建、预处理生成子单元和重试都直接保存这行的派发状态，无独立发件记录。
- 一致性：发送回执按任务、阶段、序号和当前代数匹配，且仅更新仍为 QUEUED 的单元；晚到的旧代回执不能抑制或推迟新一代。执行领取、令牌校验、租期恢复、同代排队补发及 UNCERTAIN 明确确认保持原有行为。
- 迁移：保留 V1/V2 校验，新增 `V3__merge_parse_dispatch_into_units.sql`。先停旧应用并确认无 RUNNING 单元，保存本项目七表结构与数据快照，再按四字段关联回填当前代派发信息，最后删除旧表。旧代逐条发件历史不保留，原业务数据不变。属于本机单实例停机升级，没有实施零停机双写。

| 检查 | 实际结果与证据 |
| --- | --- |
| 仓储、流程与旧库升级 | `.\mvnw.cmd --offline --batch-mode '-Dtest=ParseRepositoryTest,ParseWorkflowTest,ParseDispatchMigrationTest' test`：21 项通过、零跳过，见 `work/parse-dispatch-targeted.log`。V2 夹具包含未发送、已发送、退避、旧代记录、成功、运行中、不确定及跳过状态，验证原有字段不变、当前代回填正确、旧表移除及第二次迁移不执行。 |
| 新旧回执与恢复 | 新增旧代发送成功/失败回执晚到的回归，确认新代仍按原时间派发、发送次数与执行次数分开；原有重复发送不重识别、局部重试和未知付费结果检查继续通过。 |
| 完整构建与打包 | `.\mvnw.cmd --offline --batch-mode clean verify`：`BUILD SUCCESS`，90 项，83 通过、7 默认跳过（6 项真实媒体、1 项真实 Redis），零失败/错误；见 `work/parse-dispatch-verify.log`。已检查 JAR 含新派发器和 V3，不含旧 Outbox 类或私密配置。媒体与前端未改动，本轮未重复跑此前显式媒体及 Node 检查。 |
| 真实 MySQL 升级 | 迁移前有 5 个任务、23 个单元、24 条旧发件记录，无 RUNNING 单元。原上传、资产、任务、请求绑定及单元原有字段逐项一致，当前代派发字段与旧表一致，旧表已移除，再次 migrate 执行 0 项；迁移探针无模型调用。证据 `work/parse-dispatch-v2-backup.json` 与 `work/parse-dispatch-upgrade-receipt.json`。快照核对工具曾受 JDBC 日期序列化和 JSON 整数节点类型差异影响，规范化后比较通过，未重写业务数据。 |
| 升级后历史读取 | 新 JAR 以 dev 启动，health 为 UP；真实 GET 读回原任务 `<本机验证任务编号>`，状态 SUCCEEDED，原 ASR 37 字保留。不是再次识别。 |
| 新派发器真实 MQ 故障恢复 | 停止本项目 NameServer/Broker，通过真实页面上传无音轨样例并创建资产 8、任务 `<本机验证任务编号>`，202 后保持 QUEUED、执行尝试数 0，没有错误成功提示。重启队列后同一任务无需重新提交即 SUCCEEDED，OCR 已保存，ASR 为 SKIPPED；新浏览器刷新读取阶段无 POST，1440/390px 无横向溢出或 JavaScript 异常。证据 `work/parse-dispatch-live-receipt.json`、`work/parse-dispatch-browser-queue.log`、`work/parse-dispatch-browser-recovery.log` 及对应截图。 |

迁移原理、字段映射、MySQL DDL 边界与面试口述示例统一见 technical-notes.md 的“从独立 Outbox 合并到处理单元”。快照恢复未演练；不能声称 MySQL 整个 DDL 脚本可自动回滚。最终应用与本地队列保留运行；本轮未暂存、提交或推送。

## MyBatis-Plus 持久层迁移（2026-11-19）

- 解析重构已在本地 `codex/parse-cleanup` 提交为 `17f8795`。拉取时远程 `dev` 仍停在上传版本，独立迁移分支 `codex/mybatis-plus` 从解析 PR #3 的 `27262c1` 创建，待 #3 合并后对齐 `dev`。
- 已将上传和解析的生产仓储切到 MyBatis-Plus。视频资产单表操作复用 `BaseMapper`，事务、行锁与状态更新的条件收录在 Mapper XML。生产仓储已移除 `JdbcTemplate` 注入，测试仍可用它构造旧数据或核对真实数据库状态。现有 V1–V3、MySQL 主键和 HTTP 路由沿用。实现和结果映射复盘见 [MyBatis-Plus 持久层](technical-notes.md#mybatis-plus-持久层)。

| 检查 | 实际结果与证据 |
| --- | --- |
| 完整构建和前端检查 | `.\mvnw.cmd --offline --batch-mode clean verify` 成功，83 项通过、8 项默认跳过，零失败、零错误。8 项包括真实媒体 6 项、Redis 1 项和 MySQL 1 项。Node 上传与解析 21 项全部通过。构建日志为 `work/mybatis-plus-verify.log`。 |
| 已有数据兼容 | H2 + 正式 Flyway V1–V3 验证 V2 历史数据经 V3 保留当前代派发状态、已保存文字和失败状态，Mapper 可重新读回。完整仓储与工作流检查还覆盖同一任务 ASR/OCR 各自派发、部分结果保留、过期执行者写入拒绝等。 |
| 真实 MySQL 8.0 | 使用独立回环实例运行 `MySqlMapperIntegrationTest`，1 项通过，零跳过。覆盖上传完成失败回滚、自增主键和重复完成、并发提交复用同一任务、重复领取与旧代回执保护、PREPARE 与子单元写入一并回滚、ASR 租约过期转不确定、确认重试及原 OCR 保存。核对 UTC 毫秒值。重建数据库连接后重新读取资产和识别文字，Flyway 再次执行 0 项。日志为 `work/mybatis-plus-mysql-isolated.log`。 |
| 应用入口与打包 | 独立库数据写入后，新启动 dev 应用，关闭解析，用两个实际 HTTP GET 找回同一资产、任务和识别文字，校验了生产 Mapper 扫描与装配。另启动无私密配置的成品 JAR，健康接口返回 UP。JAR 含三个 Mapper XML、MyBatis-Plus 3.5.18、MyBatis 3.5.19 和 MyBatis-Spring 3.0.6，无本机 dev 配置。 |

原 dev MySQL 端口拒绝连接，本轮验证使用单独的 MySQL 数据目录和临时库，完成后停止测试进程并清理临时目录。未重新运行真实 Redis、MinIO、RocketMQ、媒体工具或付费 ASR。真实 MySQL 仓储测试默认为关闭，显式开启时可使用 `-Dmysql.mapper.integration=true`，以 `-Dmysql.mapper.config=<本机测试配置路径>` 为独立实例指定配置。

## 视频文字解析任务（2026-11-17）

以下保留 11 月 17 日独立 Outbox 实现的历史验收记录；当前结构与本轮检查以上方 11 月 19 日记录为准。

| 任务 | 当前产出与状态 |
| --- | --- |
| VP01 持久受理与阶段恢复 | 已实现任务/配置唯一、requestKey 绑定、任务与 Outbox 同事务、执行令牌与代数、心跳及恢复扫描；H2 可控故障验证和真实 MySQL 链路、应用重启读取通过。 |
| VP02 媒体与识别适配 | 已实现 FFprobe 检查、FFmpeg 音频分片和有界抽帧、MinIO 识别输入、百炼 Data URI 同步 ASR、本地 Tesseract；真实媒体集成 6 项及约 8 秒视频完整识别通过。识别质量边界保留。 |
| VP03 结果与重试页面 | 资料库入口、历史找回、轮询、部分结果与重试已实现；Node 新增 8 项与原上传 13 项通过，真实桌面/手机页面、刷新与应用重启读取通过。不确定计费重试使用可控测试，未人为制造真实付费超时。 |
| VP04 本地开发依赖 | FFmpeg/FFprobe、Tesseract、语言数据和 RocketMQ 5.3.4 已便携准备；安装校验、队列启动/停止/重启及主题创建实际通过，仅监听本机回环。 |
| VP05 真实完整链路与收尾 | 短视频完整链路、数据库读取、Broker 停机持久排队与恢复、页面显示已通过；构建与配置保护见下表，未验证上限性能和全部真实故障。 |

### 本轮解析实际验证

| 检查 | 已执行结果与证据范围 |
| --- | --- |
| Java 自动化 | 实际执行 `.\mvnw.cmd --offline --batch-mode verify`：`BUILD SUCCESS`，共 88 项，81 通过、7 跳过，零失败/错误，生成最终可执行 JAR；证据 `work/parse-final-verify.log`。默认跳过 6 项需显式开启的真实媒体测试和 1 项真实 Redis 测试，不要求外部服务。媒体显式运行证据单列，不将默认跳过写作通过。 |
| 持久任务与故障窗口 | H2 + 正式 Flyway 迁移 + 真实仓储，外部消息/识别/存储替身验证受理幂等、Outbox 回执失败后的重复发送、重复 MQ 不重识别、旧代和旧令牌不能保存、成功片段保留、局部重试、ASR 外部成功而数据库失败不报成功、关闭解析后的历史读取。新建仓储对象的重读不等于真实 MySQL 或独立应用 JVM 重启验收。 |
| 状态恢复与计费边界 | 可控时钟验证 QUEUED 超时同代补发、RUNNING 超时 OCR/PREPARE 新代重排、ASR 转 UNCERTAIN；手动确认才能再次提交未知 ASR，已成功 OCR/ASR 不随失败分支重跑。另有无音轨跳过与空识别文字正常完成检查。 |
| 前端逻辑与接口模拟 | 实际运行 `node --test src/test/js/parse-core.test.mjs src/test/js/upload-core.test.mjs`：21 项通过（新增解析 8、原上传 13）。覆盖请求键先持久保存、连续点击、响应丢失先 GET、状态查询失败不重建、存储失败不提交、部分结果及来源时间、不确定计费确认、轮询失败保留内容、未就绪可读历史、保存失败不报成功、纯文本显示。此处是 DOM/HTTP 替身，不是完整浏览器验收。 |
| 一次真实 ASR 探针 | `work/asr-smoke.json`：生产 `DashScopeAsrClient` 只调用一次，输入为本机生成约 8.19 秒普通话音频，返回 37 字、耗时约 2.03 秒；“视频”“消息队列”“数据库”三个测试词命中。只证明该凭据、模型和同步协议可完成此短样例，不是课程识别质量或吞吐性能结论，也未经过 MQ/完整视频处理。 |
| 媒体工具与中文截图 | 实际运行 `& .\scripts\SetupMediaTools.ps1 -Offline`：固定下载摘要核对、FFmpeg/FFprobe 9.0.2、Tesseract 5.5.3.20260724、chi_sim/eng 语言列表，以及程序生成中文截图 OCR 均通过。证据为 `work/tools/media/evidence/media-tools-receipt.json`、版本/语言文本、`chinese-course.png` 和 `chinese-course-ocr.txt`。四行中文识别正确，代码标识中的 I/l 及下划线存在错误；不能扩大为真实课程视频精度验收。 |
| 真实媒体集成 | 显式执行 `MediaPreparationIntegrationTest`：6 项通过，零跳过，见 `work/parse-media-integration.log`。使用真实工具与临时输入，覆盖 65 秒音频跨片及末片、延迟音轨初始静音、无音轨、准确抽样与尾帧、帧数/时长限制及整体非零起始时间拒绝；独立工具证据另见 `work/media-live/final/receipt.json`。不调用付费 ASR。 |
| 本机 RocketMQ | `SetupRocketMq.ps1` 校验 Apache SHA-512 并提取 5.3.4；`StartRocketMq.ps1` 实际编译本地 HA SPI、启动并创建主题；`StopRocketMq.ps1` 核验项目 PID 与命令行后停止；重启成功。监听 127.0.0.1:9876、10911、10909，10912 未开放。证据 `work/parse-rocket-restart.log` 及本地运行目录。 |
| 真实完整解析 | 浏览器通过页面上传本机合成的 158,710 字节、8.189 秒测试视频，连续点击只发送一次解析 POST。资产 4、任务 `<本机验证任务编号>` 经真实 Broker、MinIO、媒体工具、百炼与 MySQL 完成：1 片 ASR 37 字，2 帧 OCR 合计 233 字，每项只尝试一次；语音三个测试词命中。证据 `work/parse-live-receipt.json` 的 first 阶段及 `work/parse-browser-first.log`，不是课程精度/吞吐结论。 |
| 保存与页面读取 | 结束应用 JVM 并重新启动，新浏览器上下文仅 GET 找回资产 4 的同一任务及文字；刷新仍一致，无新增解析或重试 POST。桌面 1440 与手机 390px 无横向溢出和 JavaScript 异常，截图已查看。证据 receipt 的 after-restart 阶段和对应截图/日志。验收脚本曾只等旧完成状态导致刷新等待竞态，修正为同时等待刷新结束与成功提示后通过；不是新增模型调用。 |
| Broker 停机与无音轨 | 停止本项目 NameServer/Broker，再经页面提交无音轨视频：资产 5、任务 `<本机验证任务编号>` 返回 202 并保持 QUEUED、尝试数 0，页面不报解析成功。重启队列后，同一任务无需重新提交即 SUCCEEDED，ASR 为 SKIPPED，2 帧 OCR 已保存；读取阶段无 POST。证据 receipt 的 queue-noaudio / complete-noaudio 阶段及对应日志、截图。 |
| 审查与并发确认 | 独立审查发现：服务层先读到 FAILED 后，并发重试可能令最新状态变成 UNCERTAIN，旧请求会绕过确认。已在任务行锁内重新核对 `confirmUncertain`；新增回归断言拒绝时 ASR/OCR 均不重排且无新 Outbox。仓储与工作流目标测试 19 项通过，随后完整构建通过。该检查用可控状态交错验证，未额外调用真实模型。 |
| 工具与配置保护 | 所有便携下载、二进制、语言模型和证据在忽略的 `work/`；媒体脚本只提取归档，不运行安装器，不改全局 PATH、注册表或系统服务。`git check-ignore` 与 `git ls-files` 确认真实 dev 被忽略且未跟踪；扫描 85 个可入库文件未发现 dev 已配置私密值。最终 JAR 含解析代码、V2 迁移及页面，不含 dev 配置、模板或本机证据；未暂存、提交或推送。 |
| 最终交付启动 | 重新打包后，以 dev 启动最终 JAR 于 18080；实际 GET health 为 UP，解析 enabled/ready 均为 true，原语音任务仍为 SUCCEEDED、4 个处理单元可读。应用 18080 与队列 9876/10911/10909 均只监听 127.0.0.1；队列和应用保留运行，PID 与日志在忽略的 work 目录。 |

### 本轮发现与待验证限制

- 已修复本机 Tesseract 对含中文绝对路径的兼容问题：生产调用通过 stdin 输入图片，使用 EXE 所在目录和相邻 tessdata；真实完整视频 OCR 已验证。另修正抽帧尾帧遗漏、强杀后等待进程退出，以及任务行锁内重新检查不确定计费确认，分别有针对性检查。
- 当前以 `assetId + 解析配置指纹` 复用任务，非同内容视频秒传。任务/输入/消息的原子边界只在数据库事务内成立；云识别已受理而本地结果未保存的窗口仍存在，按不确定结果处理。
- 默认解析上限 30 分钟、256 MiB，60 秒 WAV 分片、5 秒抽样最多 360 帧、消费者并发 1，尚未验证这些上限的性能、费用或识别质量。
- 固定抽帧可能漏掉短暂画面；时间只表示音频分片范围或截图采样时刻。未实现句级时间对齐、代码结构还原、语义图表理解或动作理解。
- MinIO 中预处理成功而检查点未提交的孤立输入对象，以及进程强制退出遗留的本地媒体临时文件，尚无自动回收；这不影响已保存原资产，但存在开发数据占用。
- 解析配置变更后可以查看旧结果，接口支持用新请求键创建新配置任务；页面目前没有显式“按新配置重解析”入口，属于后续交互候选。
- 需求 P01—P10 的成功链路、重启读取、Broker 停机恢复已有真实证据；事务失败、重复投递、租约过期和付费未知等窗口主要用可控测试验证，未在真实付费接口上逐一制造。

显式媒体检查命令（工具路径由本仓库便携目录计算）：

```powershell
$mediaBin = Join-Path (Get-Location) 'work/tools/media/ffmpeg/ffmpeg-9.0.2-essentials_build/bin'
$ocrExe = Join-Path (Get-Location) 'work/tools/media/tesseract/tesseract.exe'
.\mvnw.cmd --offline --batch-mode '-Dparse.media.integration=true' "-Dparse.media.ffmpeg=$mediaBin/ffmpeg.exe" "-Dparse.media.ffprobe=$mediaBin/ffprobe.exe" "-Dparse.media.tesseract=$ocrExe" '-Dtest=MediaPreparationIntegrationTest' test
```

## 视频上传任务（2026-11-15）

| 任务 | 状态与证据 |
| --- | --- |
| V01 持久会话与资产 | 已实现；requestKey 唯一、uploadId 唯一资产、完成短事务与待清理标志。真实 MySQL 和 H2 均验证，独立 JVM 可按 uploadId 读回同一探针资产。 |
| V02 分片与临时进度 | 已实现有界流读取、逐片摘要、MinIO 适配器、Redis Lua 两键校验与续期；真实 Redis 3.2.100 Lua/TTL、真实 MinIO 分片写入与清理通过。 |
| V03 合并、保存与读取 | 已实现最终校验、可重试 FINALIZING、稳定对象路径、数据库保存、最近 100 条列表与 Range 内容读取；真实 3 片视频保存、下载摘要、206/416 和应用重启后读取通过。 |
| V04 刷新续传页面 | 13 项 Node 模拟检查通过；真实浏览器上传部分后刷新重选复用会话、跳过成功片、按轮补失败片、保存提示与实际播放通过。 |
| V05 审查与外部联调 | 已修复事务、初始化空值、临时清理及真实 Redis 旧版本命令兼容问题；真实服务关键流程通过，性能及全部真实外部故障仍有下述验证限制。 |

### 上传阶段实际验证（2026-11-15—16）

| 检查 | 实际执行与结果 |
| --- | --- |
| 构建与 Java 自动化 | `.\mvnw.cmd --batch-mode --offline verify`：38 项运行，其中 37 通过、1 项真实 Redis 集成测试默认跳过，零失败/错误；生成可执行 JAR。默认通过项包含仓储 5、Redis 适配器 6、MinIO 适配器 6、上传流程 12、内容 HTTP 8 项。 |
| 前端逻辑与接口模拟 | `node --test src/test/js/upload-core.test.mjs`：13 项通过。覆盖初始化前落盘、连续点击、分轮等待、刷新重选及旧分片大小、响应丢失、409/410、保存失败不报成功、禁用状态。它不是完整浏览器上传验收。 |
| 可控外部失败 | H2 + 生产迁移 + 真实仓储，外部存储/进度替身验证对象写失败不记成功、对象成功而 Redis 失败可重试、最终对象成功而数据库失败不报成功并复用对象、完成后 Redis 清空仍可从 SQL 召回。小字节样例不代表真实视频或大文件。 |
| SDK 与范围读取 | MinIO 9.0.4 实际客户端对本机 HTTP 替身验证 PUT、HEAD 摘要元数据及 Range GET；MockMvc 验证 206、416、404 和存储不一致响应。替身不是 MinIO 服务。 |
| 真实 MySQL | 使用用户指定 YAML 的连接信息，创建独立 `vibeteaching` 库，执行正式 Flyway 迁移；验证重复初始化与完成唯一约束。另起 JVM 按 uploadId 读取同一已提交资产，随后仅删除本次随机编号的探针行，不改动黑马点评业务库。 |
| 真实 Redis 连通性（2026-11-16） | 用户确认端口为 6379，本地私密配置原已一致，无需修改。沙箱内 TCP 检查实际受到访问限制；在沙箱外使用现有配置通过认证与 PING，未写入业务数据。该步骤只证明连通和认证，后续真实 Lua/TTL 验证见下一项。 |
| 真实 Redis 集成测试（2026-11-16） | `.\mvnw.cmd --offline --batch-mode '-Dupload.redis.integration=true' '-Dtest=RedisUploadProgressStoreIntegrationTest' test`：1 项通过、零失败/错误/跳过。在真实 Redis 3.2.100 调用生产 Lua，覆盖初始化、重复片、摘要冲突、非连续序号、两键 TTL 及续期、缺键/孤立 Set 拒绝与清理；仅使用随机两键，finally 确认删除。 |
| 启用后的真实 HTTP 接线 | 启用上传的真实 Spring Boot 实例可以查询 MySQL 资产列表。将对象存储指向本机未运行的端口，两次相同初始化均返回 503；数据库只保留一个初始化会话，不产生成功资产。探针行已清理，实例已停止。 |
| 默认启动与配置保护 | 从仓库根目录以 dev 启动当前 JAR，18080 的页面返回 200、health 为 UP，settings.enabled=false。JAR 含通用配置、迁移与静态页面，不含 application-dev 文件或模板；本地 dev 仍被忽略且未跟踪。 |
| 真实浏览器显示 | 使用已有 Edge + Playwright 检查默认关闭状态：桌面 1440×1000、手机 390×844 均无 JavaScript 异常、无控制台错误和横向溢出；模块与 favicon 返回 200，禁用反馈清楚，不请求未启用的资产接口。截图在忽略的 work/browser-default-desktop.png 与 work/browser-default-mobile.png。这不是完整上传验收。 |
| 真实浏览器上传（2026-11-16） | 真实三服务 + Edge + Playwright：本地生成 13,080,719 字节、1280×720 VP8 WebM，默认分为 3 片；第 0 片成功后暂停、刷新并重选，复用同会话且不重传第 0 片。对第 1 片人为注入一次 HTTP 503，第 2 片结束后才查下一轮，且只补第 1 片。重复初始化和完成返回同资产，下载 SHA-256 与原文件一致，Range 206/416 及实际解码播放通过。证据 work/browser-live-receipt.json、browser-live-paused.png、browser-live-completed.png。请求失败由浏览器注入，不等于真实 MinIO 宕机。 |
| 应用重启与真实清理（2026-11-16） | 核对 PID/项目 JAR/端口后仅重启本次 Java 应用，未重启 MySQL/Redis/MinIO。全新浏览器上下文没有 localStorage 记录，仍按同一 uploadId/assetId 读取、下载并播放；独立 JVM 确认该会话只有一条资产、COMPLETED、cleanup_pending=false、Redis 两键及三片临时对象均不存在，最终对象仍保留且大小/摘要匹配。保留验收视频在本机资料库，证据 work/browser-after-restart.json、browser-live-after-restart.png。 |
| VideoSight 显示名（2026-11-16） | `.\mvnw.cmd --batch-mode --offline '-DskipTests' package` 成功，重启本次应用后用真实 Edge 验证浏览器标题、页头和页脚为 VideoSight；续传存储键保留，原资产仍可读取，无页面异常。截图 work/videosight-brand.png。本次为显示文案修改，未重复运行业务测试，前述业务验证结果仍保留其原范围。 |

### 发现问题与修复

- `UploadService.initialize`：请求缺少 contentType 时，直接调用不可变 Set.contains(null) 会抛空指针并返回 500；已增加空值校验，统一返回 400。
- `UploadService.cleanupCompleted`：只记录清理失败日志会导致已完成会话永远不再进入过期清理；已增加与资产同事务提交的 cleanup_pending，并由调度及重复完成请求继续清理，完成后清除标志。仓储验证标志可跨实例重读，资产不因清理失败丢失。
- MinIO 9.0.4 的元数据 API 返回集合，且 Maven 需要显式 JVM HTTP 客户端依赖；已对齐 API、okhttp-jvm 和 Kotlin 依赖，并通过实际 SDK 替身读写验证。首轮测试另发现不合法的 Mockito 受检异常模拟，已修正后全部通过。
- Windows 预览进程占用 JAR 时重打包失败；停止本次预览进程后重打包成功。最新前端禁用状态修复已重新打入产物，避免检查旧资源。
- 真实 Redis 3.2.100 不支持多字段 HSET，初始化 Lua 首次执行失败；已改为同一 Lua 内逐字段 HSET，新增显式开启的真实集成测试，修复后通过。仅连接成功或模拟返回不能覆盖这一版本兼容问题。
- 本轮沙箱内默认 Java 检查停在 Mockito 初始化，已中止该次执行；在沙箱外重跑完整 verify 成功，随后独立运行真实 Redis 检查。未将中止执行计作通过。

### 未完成与限制

- 真实小视频上传及应用重启读取已通过；未验证 2 GiB 文件性能、Redis/MinIO 服务重启、所有真实外部故障或真实时钟等待过期后的自动清理。不能把可控失败注入和小视频成功扩大为这些结论。
- 本机使用用户启动的单盘 MinIO；没有冗余副本，验收不包含主机或磁盘故障恢复。当前应用及存储均仅用于本地开发。
- 当前仅支持单后端实例；临时分片持久清理可重试，进程硬退出留下的本地临时文件尚无自动回收；资产列表当前只展示最近 100 条。
- 运行数据、探针、截图和日志均在忽略目录或外部测试库中，私密连接配置不入库。发布前审查覆盖当前 44 个候选文件及原有 5 次提交中的 27 个不同历史文件版本，未发现真实密钥、媒体、运行数据或构建产物；完整历史保留既有作者信息。

## 提交顺序

以下顺序约束提交如何拆分，不自动授权提交；执行前须有用户明确的 commit 指令。

1. 先单独提交本轮范围澄清、协作规则和配置保护规则。
2. T01 工程初始化另做提交，只包含工程、构建和必要配置模板，不混入 README、AGENTS.md、docs 的变动。
3. 实际验证工程后，更新运行说明和任务进度，单独提交文档。
4. 已有代码基线后的同一功能跟进，可以将对应代码、测试和文档一起提交；纯文档调整独立提交。始终使用同一 Git 仓库，不另建文档仓库。

## M1：固定字幕与学习目标 → 生成、保存并展示总结

**当前状态**：2026-11-13 暂缓；以下保留历史任务与 T01 实际证据，不是当前开发顺序。上传方向需先完成需求讨论，再明确任务与验收。

**对应需求**：R01—R06；历史查看已确认，A01 的具体操作、A02—A03 仍是草案建议。**完成条件**：子任务完成，关键场景有实际验证证据，真实模型样例经过人工检查，审查发现的阻塞问题已处理。

### 子任务顺序

| 任务 | 产出及验收 | 依赖 | 状态 |
| --- | --- | --- | --- |
| T01 工程与运行入口 | 锁定兼容的依赖与构建方案，生成最小可启动工程和无密钥的 dev 配置模板，验证启动与构建；先独立提交工程，再更新并提交运行说明和进度。 | 需求草案 | 已完成；证据见下方 T01 记录 |
| T02 内置字幕与目标输入 | 页面显示样例，允许修改目标；验证 R01，以及可见的等待和重复点击反馈。 | T01 | 未开始 |
| T03 生成与结果展示 | 建立总结逻辑与可替换的模型调用边界；先用固定响应验证页面和接口流程。明确标注这是开发模式。 | T02 | 未开始 |
| T04 保存与重新查看 | 接入 MySQL，保存字幕快照、目标、结果和时间；实现首版历史查看，验证 R04 与保存失败场景。 | T03 | 未开始 |
| T05 真实模型接入 | 确定百炼具体模型和客户端方式，用不入库的 application-dev.yaml 提供凭据；运行真实生成并检查 R02、R03、生成失败与超时行为。 | T03、T04 | 未开始 |
| T06 验收与独立审查 | 完成下方场景，审查本次差异，核实并修复问题，同步文档，留下本地提交。 | T01—T05 | 未开始 |

T01 只验证工程入口，T03 的固定响应验证通过后 M1 也仍不能标记完成。尚未选定的技术项见 `technical-notes.md`；本轮已下载构建依赖，无需填写密钥。

### T01 实际执行记录（2026-11-12）

**产出**：Java 17 + Spring Boot 3.5.16 单模块工程；Maven 3.9.16 + 官方 Wrapper 3.3.4；通用配置、无密钥 dev 模板及本地副本；仅提供启动健康检查，未增加业务接口或页面。

**本地提交**：前置文档已存在于 `cdfb216`、`597fe42`，进入本任务时工作区与暂存区干净，无需重复提交。工程独立提交为 `9c4a374`（不含 README、AGENTS.md 或 docs）；本节与运行说明在其后以单独文档提交记录，提交号可在 Git 历史查看。本轮未 push。

| 检查 | 实际操作与结果 |
| --- | --- |
| 工具版本 | `java -version`、`javac -version` 均为 17.0.19；`.\mvnw.cmd --version` 返回 Maven 3.9.16，使用本机 JDK 17。 |
| 构建 | `.\mvnw.cmd --batch-mode clean verify` 返回 `BUILD SUCCESS`，生成 `target/vibeteaching-0.0.1-SNAPSHOT.jar`。当前无自动化测试，日志为 `No tests to run`，不能称为业务测试通过。 |
| JAR 启动 | `java -jar .\target\vibeteaching-0.0.1-SNAPSHOT.jar --spring.profiles.active=dev` 实际启动成功。检查时临时将外部 dev 文件端口设为 18081，日志确认 dev 激活且监听 18081；结束后恢复为模板的 8080。 |
| 开发启动 | `.\mvnw.cmd --batch-mode spring-boot:run "-Dspring-boot.run.profiles=dev"` 实际启动，日志确认 dev 激活、监听 8080；HTTP 检查成功后停止本轮进程。由于检查脚本终止子进程，Maven run 最后记录 `Process terminated with exit code: -1`；这不是 clean verify 的构建结果，也不是自然退出通过记录。 |
| HTTP 与监听 | 两种启动入口均请求 `/actuator/health`，显式发送 `Accept: application/json`，得到 HTTP 200、`{"status":"UP"}`。开发启动用 `Get-NetTCPConnection` 确认为 `127.0.0.1:8080` 监听；`/actuator/env` 返回 404。 |
| 启动失败 | JAR 实例占用 18081 时再启动第二个实例，第二个进程退出码为 1，日志明确显示 `Port 18081 was already in use`；检查后仅停止本轮创建的进程。 |
| 配置保护 | 写入本地副本前运行 `git check-ignore` 和 `git ls-files`，确认 dev 路径被忽略且未跟踪；提交前复核。用 `jar tf` 检查：包含 `BOOT-INF/classes/application.yaml`，不含 dev 文件或模板。产物、日志及检查脚本均在已忽略的 `target/`、`work/` 中。 |
| 提交前审查 | 检查暂存差异、文件列表和 `git diff --cached --check`；官方 Wrapper 脚本与已校验发行包一致；工程提交仅包含工程、构建和必要模板，未发现阻塞问题。此处为本轮自查，T06 独立审查尚未执行。 |

**验证中遇到的问题**：沙箱禁止直接联网，依赖下载改用批准的网络执行；首次请求 Wrapper 归档的 `.sha512` 返回 404，随后使用仓库实际提供的 `.sha1` 校验。首轮 HTTP 检查脚本未通过：Actuator 默认媒体类型为 `application/vnd.spring-boot.actuator.v3+json`，本机 PowerShell 将正文作为 `System.Byte[]`；明确请求标准 JSON 后，重复检查通过。未将这次脚本判断失败记为应用启动失败。

**验证边界**：未运行 POSIX Wrapper、业务自动化测试、浏览器页面验收、MySQL 连接、真实模型调用或任何保存/重启读取验收。T01 的健康状态不表示模型或数据库就绪，C01—C07 尚未验收。当时计划的下一任务是 T02；2026-11-13 已按用户要求暂缓，转向视频上传的需求讨论。

### 人工可核对的固定样例

S01 是为学习编写的短字幕，后续实现应保留其固定内容，以便复现比较：

> 浏览器发送 HTTP 请求到服务器。Controller 接收参数并进行基础校验。Service 处理业务流程，需要保存的数据交给持久化层写入数据库。数据库保存成功，不代表浏览器一定收到响应；网络中断可能让客户端不知道最终结果。

- G01：按顺序解释一次请求如何得到并保存结果。
- G02：只关注失败时用户可能遇到什么问题。
- G03：说明字幕中提到的 Kafka 分区策略。

预期：G01 能说明主要调用顺序；G02 能说明“数据可能已保存但客户端未收到响应”；G03 明确指出字幕没有提供相应信息。总结的原文依据应能在 S01 中找到。

### 验收方法

| 用例 | 操作 | 应观察到的结果 | 需求 |
| --- | --- | --- | --- |
| C01 输入校验 | 先修改目标并核对字幕，再清空目标或只输入空白后提交；结合调用记录检查。 | 字幕原文保持不变；空白目标有修改提示，模型调用次数为零。 | R01 |
| C02 正常生成 | 使用 S01 + G01 调用真实模型，查看结果后刷新并重启应用。 | 内容回应目标；原文依据存在；同一结果仍能读取，读取过程不再次生成。 | R02、R04 |
| C03 目标变化 | 对同一 S01 分别提交 G01、G02。 | 输出分别回应两个目标，能按上方预期人工核对；不以字符串不同作为充分证据。 | R02 |
| C04 信息不足 | 使用 S01 + G03。 | 说明字幕中没有相关信息，不编造字幕里的 Kafka 事实。 | R03 |
| C05 外部调用失败 | 用可控替身分别制造模型报错和超时，无需反复消耗真实额度。 | 页面提示失败、保留目标、恢复提交；不新增成功结果。 | R05 |
| C06 保存失败 | 在测试中让持久化操作失败。 | 页面说明未保存成功，保留目标、恢复提交能力，不新增成功记录或进入不存在的成功详情；不强制本轮实现“仅重试保存”。 | R05 |
| C07 连续点击 | 在同一页面连续点击生成，观察按钮和浏览器请求。 | 生成期间有反馈且提交按钮禁用，只发出一次生成请求。该结果不代表服务端具备全局幂等。 | R06 |

真实模型重点验证 C02—C04；可控替身验证异常路径。优先为持久化、失败后不报成功和外部调用边界保留有意义的自动化测试；同时进行实际页面操作。开发时再补充实际命令，当前表格是验证计划，不是通过记录。

### 完成后应能解释的知识点

1. **调用链**：页面提交后，Controller、Service、模型调用和持久化分别接收什么、返回什么。
2. **两类输入**：字幕是分析材料，学习目标表达用户需求；未来由视频转写提供字幕，总结逻辑仍可复用。
3. **持久化**：内存与持久保存有什么区别，结果编号如何用于重新读取，为什么保存输入快照。
4. **失败边界**：模型生成成功为何不等于保存成功；本地事务无法撤回已经发生的外部模型调用。
5. **验证边界**：固定响应能证明什么，真实模型验收为何需要人工核对，为什么不能断言每次措辞一致。
6. **请求边界**：按钮禁用只能覆盖什么场景，客户端未收到成功响应为何不一定表示服务端没有保存。

### 每个子任务完成时补充的证据

- 实际改动、运行或测试命令及结果；真实模型的人工检查结果只在 T05/T06 填写。
- 未运行的检查、已知限制和待解决问题。
- Code Review 中已确认的问题、处理结果及验证情况。
- 对应提交编号；状态仅在具备证据后更新，不把“代码已生成”当成“验收通过”。

## M1 之后的候选

原规划中的视频上传已完成基础真实验收；语音转写、画面文字、持久后台任务和进度展示于 2026-11-17 进入当前实现与验证。多轮追问、会话记忆、长视频检索及多轮 Agent 仍为候选，不因接通 ASR 或 MQ 自动进入实现范围。
