# Maintenance SOP (M06 / R06)

Scope: source-maintenance baseline; Paper 26.4.1 / Java 25. This is not a production deployment authorization.
Use a clean worktree; build outputs, runtime data and credentials never go into Git.
The source repository, live server and private restoration archives have distinct lifecycles.

## 1. Choose the smallest sufficient check

| Change | Always | Escalate only when needed |
|---|---|---|
| Reward quantities / copy | Validate the edited rule, generated game/guide projection, one sample allocation | Historical snapshots/claim states differ: transaction/compatibility test |
| New template / event | Validate IDs, goal type/weight sum and rewards; simulate open→complete/expire→claim | New native game evidence type: one isolated non-OP success and one failure |
| Guide/locale | Build in isolated staging, one target navigation/search and no secret/private fields | Upstream plugin API or item ID changes: version pin and real guide test |
| Pure Java policy | Build affected modules; run the corresponding representative test from REUSABLE-MODULES.md | Persistence / bridge / permission behavior changed: additional focused test |
| Claim, ledger, migration, permissions | Test rejected action, restart/replay/duplicate and prior snapshot compatibility; one runtime non-OP route | No safe migration/rollback: do not release |
| Upstream plugin / client update | Verify source, license, version and hashes; one compatibility path | If narrow patch still required, compare upstream and keep exact guarded target |
| Ops / backup | Test isolated fixture and static production files read-only; no full-world restore as routine validation | Disaster-recovery plan separately schedule staged restore |

Rules for all changes: do not re-run all 16 chapters unless shared irreversible behavior changes; no blanket load test for static content edits. Failed mandatory checks block release; record the exact command, versions, outcome and known limits.

## 2. Release checklist

1. Review diffs against the current release; record scope, expected behavior, migrations, disable switches and prohibited downgrade paths.
2. Build with pinned Java 25 dependencies in a clean directory. Pin artifact bytes/SHA256, repository commit, provenance, selected tests and any non-reproducible ZIP timestamp details. Do not claim official artifact byte-identical unless checked.
3. Validate the game/guide projection and version alignment using **synthetic or authorized isolated state**, never a copy of a player's live ledger in Git.
4. Confirm private backup with current release + previous release manifests. Announce actual maintenance window if required. Use the reviewed local driver and reusable release flow; archived historical scripts are evidence, not a universal deployer.
5. Publish only approved artifacts and configs in one coherent set; keep ordinary feature flags gated. Never run source hooks from repository against production automatically.
6. Check main process health, plugin load/compat guard, public guide and one representative behavior; close isolation instance. Retain a concise release note and authoritative manifest; no repeated screenshots or per-chapter check for generic changes.

## 3. Rollback boundaries

- Prefer disabling the changed feature without downgrading the current compatible data reader.
- New frozen activities/claim receipts cannot be read by arbitrary older binaries. Do not replace ledgers with old versions when new progress exists; use compatible migration/fix-forward or explicitly reviewed freeze.
- Ordinary rollback: restore only matched artifacts/configs from the verified release combination, not world or account snapshots.
- Disaster recovery: restore the latest **whole private cold backup** to an isolated directory first; compare checksums and data compatibility, then get explicit permission for switching the live instance.
- A verified archive on the same disk protects version rollback but not drive loss. Independent encrypted copy/destination and retention schedule need a separate decision; never commit private backups in Git.

## 4. Maintenance entrances

| Area | Primary source of truth |
|---|---|
| Main rules | [Canonical rule and projection mapping](RELEASE-FOUNDATION.md); never edit frozen runtime state |
| Guide content | guide/content and generated projection; run guide/build.py only in isolated root for preview |
| Localization | locale directories and patches with upstream revision/hash |
| Client packs | packs lock + reviewed overrides; official binary dependencies fetched separately |
| Backups | ops/backup_manifest.py contract; ops/patch_daily_backup.py pinned candidate generator; see BACKUP-MANIFEST.md |
| Data observations | tools/activity_summary.py aggregate-only template; production D/E collector, fixed cohort and raw rows remain private |

Keep one maintenance entry per task: purpose, source, dependencies, example/check, rollback guard, last version/date and limitations. Reserve extraction into independent plugin packages for concrete cross-project demand.

## 历史候选归档

每次发布收尾，对候选按已发布证据、待观察、有效回退、已停用预览分类。源码以 Git 为主；实例私有设置、实际回退点、待观察证据单独保留。仅对停止使用的候选中 SHA-256 相同、可恢复的静态构建产物去重，写明原路径、保留路径和哈希；用既有 QA 静态清理工具时先生成计划并校验恢复源。不得以目录时间或名称判断可删，不能清理真实世界、账本、唯一输入或现行回退。已停止使用的候选不直接重跑旧发布器；新变更从当前源码重新构建。可重建预览在需要时按清单恢复，不为每次更新重新打包整个历史。
