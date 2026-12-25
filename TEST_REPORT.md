# 报销审批 API · 首轮修复版 H2 测试报告

**21 项通过，失败 0，错误 0，跳过 0。** 本报告整理自首轮修复版的 Maven Surefire XML 和演示日志。本页保留历史运行记录。后续复验选跑 13 项 H2 业务测试，并完成 PostgreSQL 普通业务验证，详见[业务复验报告](BUSINESS_REGRESSION.md)。

## 结果与范围

| 项目 | 首轮记录 |
|---|---|
| H2 内存库与本地 HTTP 测试套件 | 合计 21 项，含配置检查、真实 HTTP 请求和服务层回滚用例 |
| 同版本审批竞争 | 批准 200、驳回 409，最终 APPROVED、版本 2，审计从两条增加到三条 |
| 权限拒绝 | 员工批准或驳回本人的单据均为 403，两次测试均比较了单据和历史的前后快照 |
| H2 文件库重启演示 | 第二个进程读回相同的审批结果与三条审计，单独记录，不计入 21 项 |
| PostgreSQL | 此轮未执行，后续普通业务结果见上方报告 |

首轮环境为 Linux x86_64、JDK 17.0.21.1、Maven 3.9.9、Python 3.12.14、Spring Boot 3.5.16 与 H2 2.3.232。原有 11 项基线通过。新增的 10 项中，修复前 6 项失败，修复后 10 项全部通过。下表统计的是合并后的同一次完整运行。

## 逐项记录

测试类为 [ExpenseApiTest](src/test/java/dev/portfolio/expense/ExpenseApiTest.java)。顺序、名称和用时取自 Surefire XML。带编号的测试来自同一方法的不同参数。单项用时包含测试环境开销，不能当作接口延迟。

| # | 通过的场景 | 用例名 | 秒 |
|---|---|---|---:|
| 1 | 拒绝非文本、NUL 和过长的描述 | `descriptionRequiresDatabaseSafeText` | 1.666 |
| 2 | 版本须为非负 JSON 整数 | `versionMustBeAJsonInteger` | 0.925 |
| 3 | 演示账号配置拒绝非回环地址 | `demoAccountsRequireLoopback` | 0.009 |
| 4 | 金额、版本和请求参数校验 | `validatesDecimalMoneyAndRequestVersion` | 1.001 |
| 5 | 草稿仅创建者可见，经理不能提前查看或代提交 | `draftBelongsToItsCreatorAndReviewersCannotSeeItEarly` | 1.832 |
| 6 | 检查身份认证和写操作的 CSRF 保护 | `requiresBasicAuthenticationAndCsrfForWrites` | 0.064 |
| 7 | 非法驳回理由不改变单据或历史 | `invalidReasonCannotRejectOrAppendAnAudit` | 1.146 |
| 8 | 驳回要求说明，终态不能再次批准 | `rejectionRequiresAReasonAndPreventsLaterApproval` | 0.739 |
| 9 | 员工分页时不返回他人的单据 | `ownerPaginationDoesNotLeakOtherEmployeesRequests` | 0.587 |
| 10 | 同一版本的并发批准和驳回只能有一个成功 | `competingApprovalAndRejectionOnlyProduceOneDecision` | 0.891 |
| 11 | 状态筛选保留数据范围和分页边界 | `statusFilterPreservesVisibilityAndPagination` | 1.064 |
| 12 | 审批审计写入失败，单据状态回滚 | `rollsBackTheStateChangeIfAuditWriteFails` | 0.568 |
| 13 | 员工自批返回 403，单据与历史不变 | `forbiddenDecisionLeavesExpenseAndAuditUnchanged(String)[1]` | 0.646 |
| 14 | 员工自驳返回 403，单据与历史不变 | `forbiddenDecisionLeavesExpenseAndAuditUnchanged(String)[2]` | 0.615 |
| 15 | 精确保存金额上下限，非法金额不落库 | `moneyBoundariesAreExactAndInvalidAmountsNeverCreateRows` | 0.814 |
| 16 | 创建审计写入失败，草稿一同回滚 | `failedInitialAuditRollsBackTheDraft` | 0.006 |
| 17 | 批准成功后，历史按版本有序追加 | `approvesWithAnOrderedAppendOnlyHistory` | 0.486 |
| 18 | 重复字段、尾随 JSON、额外字段无法创建草稿 | `ambiguousJsonCannotCreateExpenses` | 0.316 |
| 19 | 自报的身份和角色标头不能改变当前账号 | `identityAndRoleComeFromTheAuthenticatedAccount` | 0.634 |
| 20 | 仅有 VIEWER 角色的测试账号被拒绝 | `ambiguousOrUnsupportedAccountCannotAccessExpenses(String)[1]` | 0.299 |
| 21 | 兼具员工和审批者角色的测试账号被拒绝 | `ambiguousOrUnsupportedAccountCannotAccessExpenses(String)[2]` | 0.295 |

## 并发与回滚怎样验证

两个 HTTP 客户端用同一经理账号的独立会话，对待审版本 1 发出相反的决定。测试事务暂时锁住目标行，在 H2 的会话表里观察到两条 UPDATE 均在等待后才放行。测试随后核对成功响应、最终状态、旧历史和新增审计。复现时允许任一方成功，必须恰好有一次 200 和一次 409。

回滚用例使用临时数据库约束分别拒绝创建和审批的审计写入，直接调用 Spring 管理的服务。前者验证没有留下新草稿，后者验证单据仍为待审版本 1 且历史未变。未单独验证所有数据库异常的 HTTP 响应。

## 启动入口与证据

在含 `pom.xml` 的仓库根目录执行下列命令。

```shell
mvn -B clean verify
python -X utf8 demo.py
```

以上两步分别构建和演示。测试报告目录为 `target/surefire-reports/`。下列内容节选自首轮入口日志。

```text
Concurrent decisions: approve=200, reject=409, status=APPROVED, version=2, audit=2->3
[INFO] Tests run: 21, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 18.83 s -- in dev.portfolio.expense.ExpenseApiTest
[INFO] BUILD SUCCESS
[INFO] Total time:  24.436 s
1. Alice 创建了草稿；Bob 和经理都看不到未提交的草稿。
2. 经理在待审列表找到已提交的单据并批准；旧版本审批被拒绝（HTTP 409）。
3. 查询到三条审计记录：CREATE → SUBMIT → APPROVE。
4. 重启服务后，审批结果和三条审计记录仍在，演示通过。
=== expense-approval：通过 ===
```

顺序演示验证的是过期版本和重启持久化，另有独立测试验证同时更新。本记录不覆盖生产部署、吞吐量、多机容灾、远程 GitHub Actions 或 Windows 实机验证。
