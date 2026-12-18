# 安全政策 · Security Policy

## 支持的版本

| 版本 | 状态 |
| --- | --- |
| `0.7.156-api-standardization` (`main`) | 当前维护版本 |
| `0.7.155` 及更早版本 | 不再提供独立修复补丁 |

## 关注的安全与完整性范围

作为服务端/客户端双端世界生成模组，本项目重点关注以下风险面：

1. **命令权限绕过**：`/greatwall` 管理子命令必须严格要求 OP 权限等级 `2`，防止未授权玩家触发诊断导出、重绘或查询任务。
2. **网络载荷与调试通道**：服务端与客户端间的载荷校验（如长度限制、会话与修订号校验、反序列化边界）。
3. **存档与路径遍历**：`WorldManifest`、`SegmentCacheStore`、`ChunkEvidenceStore`、`HistoryJournal` 与 `DiagnosticExporter` 对文件名、SHA-256 校验、大小上限（防止 OOM）及原子替换的约束。
4. **构建与依赖链完整性**：`gradle/verification-metadata.xml` 与本地依赖校验机制。

## 漏洞反馈方式

如果你发现了安全漏洞、权限绕过或可导致服务端崩溃/存档损坏的问题，**请勿直接在公开 Issue 中披露可复现利用细节**。

请通过以下方式联系维护者：

- 在 GitHub 仓库的 **Security → Advisories → Report a vulnerability** 提交私密安全报告（推荐）。
- 若无法使用 GitHub Advisories，请在 Issue 中仅简要说明“涉及安全/存档完整性问题，请求私信对接”，不要附上敏感日志或利用载荷。

收到报告后，我们将核对问题范围、评估对现有存档及联机服务端的影响，并在修复完成后于发布说明中致谢（除非你希望保持匿名）。
