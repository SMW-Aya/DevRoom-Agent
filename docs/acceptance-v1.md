# DevRoom 首版验收记录

2026-12-03（北京时间）。在项目根目录执行。使用 Java 21.0.10、Maven 3.9.9、Spring Boot 3.5.4、文件型 H2 2.2.224。完整 Maven 构建为 **25 项通过、0 项失败、1 项跳过**，生成 `target/review-room-0.1.0.jar`。

主流程通过真实 Spring 控制器、后台调度器和临时文件数据库执行。MockMvc 在进程内驱动 Servlet 请求。重启指关闭 Spring 应用上下文后用同一个 H2 地址重新启动。浏览器操作、实际 TCP 上的 HTTP/SSE、MySQL 和供应商实测的状态单独列出。

## 模块 01 至 06 复核

| 用例 | 操作 | 预期 | 实际 | 证据 |
| --- | --- | --- | --- | --- |
| 01 无密钥启动 | 打包 JAR 用临时 H2 启动。用 MockMvc 请求设置和房间列表 | 初始化新库，演示模式可识别 | **通过进程内验证**。非 Web JAR 启动成功，设置返回 200 和 `demo:true`，房间列表为空 | `StartupSmokeTest`、[命令输出摘录](acceptance-evidence.txt) |
| 02 消息、隔离、迁移 | 12 个并发请求重发同一 ID，检验变更正文冲突、房间归属、引用、唯一序号和已有库重复初始化 | 一次提交、序号有序，保留原数据 | **通过**。一条记录落库，重试返回原消息，改正文得到 409。越权路径得到 404，非法引用得到 400。旧房间迁入默认项目，重启仍可读取 | `ProjectRoomApiTest`、`DatabaseRestartTest` |
| 03 多角色、插话、超时 | 执行角色接力；用闩锁让旧模型结果在新消息写入后返回；执行超时、非法响应、路由上限和重复完成用例 | 拒绝迟到或重复提交，错误可恢复 | **通过**。超时记录 `FAILED/MODEL_TIMEOUT`，同一服务内重新 @ 可继续。进程内伪供应商完成请求和解析断言 | `DiscussionTest`、`StartupSmokeTest` |
| 04 草稿事务 | 同时确认同一草稿，制造新增消息与过期草稿竞态，核对伪造引用、完成待办与决定替换 | 一次写入，旧草稿和错误来源被拒，保留历史 | **通过**。已确认记录一致，旧草稿返回 409，伪造来源请求被拒，记录状态和关联可追查 | `ReviewApiTest`（5 项） |
| 05 跨对话记忆 | 在空白个人对话查询决定和待办，完成及替换后重新查询，跨项目重复提问，并用目标与选择的有效背景建房 | 依据当前项目最新状态回答，来源可打开 | **通过**。旧决定仍可追溯，新会话采用有效决定，完成待办显示 DONE，其他项目不见这些条目 | `AssistantApiTest`、`DatabaseRestartTest` |
| 06 页面资源和前端状态 | 请求静态页面与脚本。Node 模拟浏览器事件、请求和 SSE，触发重试、失效快照与切房 | 加载资源、复用请求 ID、进入重连和失败状态，切房后忽略旧事件 | **通过组件验证**。来源定位处理、请求 ID、去重和房间隔离断言均通过 | `StartupSmokeTest`、`node scripts/check-workbench.cjs` |
| 06 浏览器端到端 | 尝试在回环端口启动 JAR，作为浏览器连接的 API | 在浏览器完成正常、失败后继续及重连路径 | **受环境限制**。Tomcat 绑定返回 `Operation not permitted`。真实浏览器、键盘与窄屏实操、浏览器断网恢复均未验收 | [命令输出摘录](acceptance-evidence.txt) |

## 首版主流程

| 用例 | 操作 | 预期 | 实际 | 证据 |
| --- | --- | --- | --- | --- |
| 1 建项目与评审室 | 从空库创建「活动报名」→「候补机制」，发候补需求并 @产品 | 产品提排队规则，后端点名测试，测试回复确认与过期的并发边界 | **通过**。#2 产品提出按队列递补；#3 后端 @测试；#4 测试引用 #3，提出并发只有一方成功 | `FirstReleaseAcceptanceTest`，`RELEASE 01` |
| 2 回合中插话 | #5 发起下一轮，检查状态为 RUNNING，发送 #6「首版只做站内确认」 | 旧批次失效，新批次保留约束 | **通过**。房间版本增加 1，历史中的 #7–#9 都采用新约束；受控闩锁用例另行证实旧模型真实返回后仍无法提交 | `RELEASE 02`、`DiscussionTest#newMessageAndPauseInvalidateInFlightResultsAndRetries` |
| 3 草稿与重复确认 | 生成草稿，检查来源；编辑决定、选择决定和测试待办；重复确认并执行 SQL 查实际行 | 生成阶段项目记录为空，确认只写一份有效决定和待办，保留待定问题和原稿 | **通过**。决定来源 #6/#7，待办来源 #9。按草稿 ID 查询数据库得到 1 条决定、1 条待定问题、1 条待办 | `RELEASE 03`、`ReviewApiTest` 的并发确认用例 |
| 4 重启和最新待办 | 重开应用及同一个文件库。用全新会话提问，点查消息端点，完成待办后再开会话提问 | 原决定与消息仍可查，待办从 OPEN 变为 DONE | **通过**。消息历史一致。新对话读到「按队列递补、站内确认」及测试待办，来源端点返回原文。完成后开放待办为空 | `RELEASE 04` |
| 5 项目隔离 | 在第二个项目新建对话并发相同问题，用第二项目路径读第一个项目的来源 | 返回缺口，无首项目数据 | **通过**。决定、待定、未完成和已完成待办皆为空，提示发起评审，跨项目来源返回 404 | `RELEASE 05` |
| 6 模型超时 | 将演示模型超时设为 100 ms 发送消息。用正常配置重启并 @测试 | 失败可见，历史保留，可继续 | **通过**。历史包含原消息和 SYSTEM 失败说明，重启后 QA 回复。另有受控模型在同一进程恢复的用例 | `RELEASE 06`、`DiscussionTest` |
| 7 SSE 重连 | 打开异步 SSE，关闭客户端流，离线写消息并等角色结束，携带 `Last-Event-ID` 重新订阅 | 以最新快照恢复全部有序消息 | **通过进程内验证**。重连事件 ID 为最新修订号，完整 #1–#9 与消息端点相同。TCP 断线未实测 | `RELEASE 02`、`ProjectRoomApiTest` |
| 8 MySQL 事务 | 用本机 MySQL 8.0.42 初始化隔离的临时库，同时检查本机 socket 和 Docker | MySQL 启动，运行重复发送、重复确认和草稿过期事务 | **受环境限制**。mysqld 在初始化时触发 signal 11，默认 MySQL socket 无法连接，Docker 守护进程不可用。MySQL 启动、迁移和事务未验收 | [命令输出摘录](acceptance-evidence.txt) |
| 9 真实供应商及 HTTP 协议 | 检查 `ROOM_MODEL_KEY` 和本地配置；跑协议测试的进程内及回环 HTTP 参数 | 有配置及访问时取得供应商回复，协议覆盖请求和解析 | **供应商未运行**，本次无有效模型凭据。**进程内协议通过**，回环 HTTP 参数因绑定权限跳过 | `DiscussionTest#realAdapterUsesScopedContextAndParsesAPseudoProviderResponse`、[命令输出摘录](acceptance-evidence.txt) |

## 发现、修复与重测

首次走到草稿时，实际结果是「优先明确首版范围。讨论原文：“首版只做站内确认”」。草稿选择器只判断最后一条用户消息，因而丢了候补主题和验收项。已让演示模型依据房间标题和讨论快照识别候补，关联真人的范围约束、产品的排队规则以及测试的并发说明。留存的回归在修复前失败，修复后同时通过草稿文本、来源解析、记录行数与重启后的个人助理结果。

## 实际命令

```bash
mvn -o -B clean verify
mvn -o -B -Dtest=FirstReleaseAcceptanceTest#demoFromEmptyDatabaseThroughRestartAndProjectIsolation test
mvn -o -B -Dtest=FirstReleaseAcceptanceTest test
node --check src/main/resources/static/workbench.js
node scripts/check-workbench.cjs
```

```bash
d=$(mktemp -d /tmp/devroom-accept-h2.XXXXXX)
ROOM_PORT=18087 ROOM_MODEL_KEY= ROOM_DB_USER=sa ROOM_DB_PASSWORD= \
  ROOM_DB_URL="jdbc:h2:file:$d/demo" java -jar target/review-room-0.1.0.jar

ROOM_MODEL_KEY= ROOM_DB_USER=sa ROOM_DB_PASSWORD= ROOM_DB_URL="jdbc:h2:file:$d/offline" \
  java -jar target/review-room-0.1.0.jar \
  --spring.main.web-application-type=none --review.worker.enabled=false
```

```bash
d=$(mktemp -d /tmp/devroom-accept-mysql.XXXXXX)
mysqld --no-defaults --initialize-insecure --datadir="$d/data" --log-error="$d/init.log"
mysqladmin --protocol=SOCKET --socket=/tmp/mysql.sock ping
docker info --format '{{.ServerVersion}}'
```

CI 风格报告由 Maven 写到 `target/surefire-reports/`。本次工作区缺少 Git 元数据。依总控约定，本次没有执行提交、推送或部署。
