# 报销审批系统 v2 · H2 与 PostgreSQL 业务复验

**本次范围内全部通过。** 使用首轮修复版的原始应用和测试代码。H2 本次选跑 13 项业务用例，失败、错误和跳过均为 0。PostgreSQL 17.12 上验证了独立批准、独立驳回、过期版本拒绝、双进程并发和应用及数据库重启。没有发现需要修改业务代码的缺陷。

首轮的 21 项是另一轮完整 H2 记录。本次只选了其中 13 项，余下 8 项未执行。PostgreSQL 使用单独的业务流程，未把 H2 用例数计入 PostgreSQL。

## PostgreSQL · 三张合成单据

隔离的临时本地数据库、两个 Java 进程、同一份 JAR 和同一个临时 schema。每张单都由第一个进程新建，返回 201、DRAFT、版本 0。提交后返回 200、SUBMITTED、版本 1。第二个进程核对详情和待审列表。三张单的金额也都从 SQL 直接读回核对。

| 单据与金额 | 业务动作及 HTTP 结果 | 最终记录 | 审计 |
|---|---|---|---|
| 市内交通 32.50 | 批准 200，随后带旧版本驳回 409 | APPROVED，版本 2 | 仅新增 APPROVE |
| 公交车票 8.20 | 填写理由驳回 200，随后带旧版本批准 409 | REJECTED，版本 2 | 仅新增 REJECT |
| 火车票 50.75 | 两进程同时使用版本 1。批准 200，驳回 409 | APPROVED，版本 2 | 仅新增 APPROVE |

- 前两张单逐次比较过期请求前后的数据库快照，单据及完整历史均相同。
- 第三张单使用项目原有测试辅助函数暂时锁住目标行，观察到两个 Java 进程的 UPDATE 同时等待，再释放锁。胜方可以不同。断言要求恰好一次 200、一次 409。
- 三张单均核对 CREATE 和 SUBMIT 完整保留，新增一条与胜方一致的事件，逐项比较版本、动作、前后状态、操作人和意见。两个进程读回的详情和历史一致。
- 关闭两个 Java 进程，再正常停止 PostgreSQL。从同一个数据目录重启 PostgreSQL，启动全新的 Java 进程。重启后 3 张单据、9 条审计的 SQL 快照与 HTTP 返回值均与重启前一致。最后停止临时实例并清理本次合成数据。

## H2 · 本次选跑用例

下表取自本次 Surefire XML，时间为用例耗时，不代表接口性能。

| # | 业务场景 | 测试方法 | 秒 | 结果 |
|---|---|---|---:|---|
| 1 | 拒绝非文本、NUL 和过长的描述 | `descriptionRequiresDatabaseSafeText` | 1.833 | 通过 |
| 2 | 版本须为非负 JSON 整数 | `versionMustBeAJsonInteger` | 1.007 | 通过 |
| 3 | 金额、版本和请求参数校验 | `validatesDecimalMoneyAndRequestVersion` | 0.961 | 通过 |
| 4 | 非法驳回理由不改变单据或历史 | `invalidReasonCannotRejectOrAppendAnAudit` | 1.099 | 通过 |
| 5 | 驳回要求说明，终态不能再次批准 | `rejectionRequiresAReasonAndPreventsLaterApproval` | 0.749 | 通过 |
| 6 | 员工分页时不返回他人的单据 | `ownerPaginationDoesNotLeakOtherEmployeesRequests` | 0.638 | 通过 |
| 7 | 同一版本的并发批准和驳回只能有一个成功 | `competingApprovalAndRejectionOnlyProduceOneDecision` | 0.903 | 通过 |
| 8 | 状态筛选保留数据范围和分页边界 | `statusFilterPreservesVisibilityAndPagination` | 1.096 | 通过 |
| 9 | 审批审计写入失败，单据状态回滚 | `rollsBackTheStateChangeIfAuditWriteFails` | 0.676 | 通过 |
| 10 | 精确保存金额上下限，非法金额不落库 | `moneyBoundariesAreExactAndInvalidAmountsNeverCreateRows` | 0.821 | 通过 |
| 11 | 创建审计写入失败，草稿一同回滚 | `failedInitialAuditRollsBackTheDraft` | 0.009 | 通过 |
| 12 | 批准成功后，历史按版本有序追加 | `approvesWithAnOrderedAppendOnlyHistory` | 0.508 | 通过 |
| 13 | 重复字段、尾随 JSON、额外字段无法创建草稿 | `ambiguousJsonCannotCreateExpenses` | 0.337 | 通过 |

同版本并发的 H2 结果为驳回 200、批准 409，版本从 1 增至 2，审计从两条增至三条。与 PostgreSQL 胜方不同，两个数据库都满足仅一方成功。另行运行的默认演示使用 H2 文件，顺序批准后用旧版本驳回得到 409，重启后读回批准结果及三条原始历史。

## 精确入口与复现

本次使用 Linux x86_64、Corretto JDK 17.0.21.1、Maven 3.9.9、Python 3.12.14、Spring Boot 3.5.16、H2 2.3.232、pgJDBC 42.7.11、PostgreSQL 及 psql 17.12。项目采用本地合成数据，未连接外部业务数据库。

在含 `pom.xml` 的仓库根目录使用 Bash。此次 Maven 缓存完整，使用了离线参数 `-o`，新机器首次构建应去掉该参数以便下载依赖。选例只对本次启动生效。

```bash
mvn -o -ntp clean verify '-Dtest=ExpenseApiTest#moneyBoundariesAreExactAndInvalidAmountsNeverCreateRows+descriptionRequiresDatabaseSafeText+ambiguousJsonCannotCreateExpenses+versionMustBeAJsonInteger+invalidReasonCannotRejectOrAppendAnAudit+failedInitialAuditRollsBackTheDraft+approvesWithAnOrderedAppendOnlyHistory+validatesDecimalMoneyAndRequestVersion+rejectionRequiresAReasonAndPreventsLaterApproval+competingApprovalAndRejectionOnlyProduceOneDecision+rollsBackTheStateChangeIfAuditWriteFails+ownerPaginationDoesNotLeakOtherEmployeesRequests+statusFilterPreservesVisibilityAndPagination'
python -X utf8 demo.py
```

上述命令分别执行 Maven 干净构建和 `demo.py`。下面的命令从仓库根目录继续，要求 PATH 中已有 `initdb`、`pg_ctl` 及 `psql`，以普通本地用户执行。它使用上一步的 JAR 和独立临时数据目录。

```bash
PYTHONPATH=. python -B -u -X utf8 scripts/pg_business.py
```

附带的复验脚本位于 `scripts/`，复用 `demo.py` 的启动器和 HTTP 客户端，以及 `postgres_demo.py` 的 SQL 快照和并发同步函数。它只串联普通业务场景并重启临时数据库，没有直接执行包含其他场景的 PostgreSQL 默认主流程。项目应用源码、现有测试和原启动脚本未改动。

## 实际输出

**H2 入口节选**

```text
Concurrent decisions: approve=409, reject=200, status=REJECTED, version=2, audit=2->3
[INFO] Tests run: 13, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 15.44 s -- in dev.portfolio.expense.ExpenseApiTest
[INFO] BUILD SUCCESS
[INFO] Total time:  22.470 s
4. 重启服务后，审批结果和三条审计记录仍在，演示通过。
=== expense-approval：通过 ===
```

**PostgreSQL 本次输出**

```text
PostgreSQL 17.12 (Debian 17.12-0+deb13u1)
approve create=201 DRAFT v0; submit=200 SUBMITTED v1; second JVM sees queue; amount=32.50
approve decision=200; stale opposite decision=409; SQL snapshots identical
approve final=APPROVED version=2; audit=2->3; two JVM reads identical
reject create=201 DRAFT v0; submit=200 SUBMITTED v1; second JVM sees queue; amount=8.20
reject decision=200; stale opposite decision=409; SQL snapshots identical
reject final=REJECTED version=2; audit=2->3; two JVM reads identical
race create=201 DRAFT v0; submit=200 SUBMITTED v1; second JVM sees queue; amount=50.75
PostgreSQL observed both API processes waiting at UPDATE.
race approve=200 reject=409
race final=APPROVED version=2; audit=2->3; two JVM reads identical
Both JVMs stopped; PostgreSQL stopped.
Restart PostgreSQL + fresh JVM: 3 expenses, 9 audit rows; SQL and HTTP snapshots all identical.
PASS: isolated PostgreSQL regression complete. Temporary instance stopped and removed.
```

## 验证范围

本次限普通软件功能与数据持久化，未复跑全部 21 项、未做安全调查或凭据检查，未在 PostgreSQL 上执行 H2 专用故障注入。重启为正常关停后重启，未模拟断电、跨机器容灾或压力负载。复验时未验证远程 CI 或 Windows 实机环境，未进行生产部署。
