# Cold backup source contract (M04)

**Candidate, not activated.** Previous daily-backup.py selected optional existing paths after stopping and verified only top-level members; this omitted guide/p4_policy_projection.py even though guide/build.py conditionally imports it for P4 reward policy. The new small contract retains the previous private/runtime scope and BlueMap compatibility optional outputs, adds the missing local module + UX maintenance text, and checks required guide source files/directories explicitly. It statically audits current local Python imports so an added local module not in the list fails preflight. Other new content/asset dependencies should be added to REQUIRED; directory tar recursion preserves new files but cannot automatically infer semantic build dependencies.

- `ops/backup_manifest.py`: required/optional list, preflight, exact selected/required tar member checks. This is a read-only inventory tool unless called by the existing backup routine.
- `ops/patch_daily_backup.py`: exact prior SHA256 guard, creates a candidate outside live. It adds a pre-stop and pre-archive manifest check and replaces the prior top-level-only test with exact checks. No changes to existing stop, lock, timeout, recovery, rotation, or SHA steps.
- `ops/test_backup_manifest.py`: isolated synthetic tar + missing source/omitted archive/local module drift failures and single-file restore SHA check.

Commands from a clean worktree:

```sh
python3 -B ops/test_backup_manifest.py
python3 -B ops/patch_daily_backup.py --source /path/to/reviewed/daily-backup.py --out /path/to/isolated/daily-backup.py
# Copy ops/backup_manifest.py to that same isolated directory, then:
python3 -B /path/to/isolated/daily-backup.py --self-test
```

Fresh source baseline: SHA256 `6309c1f12a1f5d5d7afe4ccb6de19cc7878f2d881170a1189f204a8fb3d5902b`. Candidate hash on this baseline: `35b0e56c3cf59b5d25ad77f30fecd70d83a0528457782b092516be0d6c09b3be`. Both verified on 2026-12-29. Synthetic fixture passed 43 metadata-entry checks, missing module/archive and local import drift rejected, restored projection bytes SHA256 matched. Existing retention self-test passed dry-run/rotate/checksum protection in temporary directory. Current source metadata verified 42 required entries excluding the newly introduced helper, all existing optional target types accepted, and guide imports covered. Production daily-backup.py unchanged.

Integration after review: compare source hash, stage helper + candidate script locally, run checks, save exact prior script privately, then install both only outside an active maintenance window/backup lock and keep permissions. Run `python3 -B backup_manifest.py --root /path/to/server` from a safe operator terminal for a read-only preflight; use the next scheduled valid cold-backup result as operational evidence (no immediate forced stop). Rollback the script/manifest as a matched pair; never restore player progress merely to roll back a backup script. Actual world restore not performed here.

Export boundary: this script describes private runtime paths so the operator can archive them privately; it never makes those contents repository-eligible. Generated outputs can usually be rebuilt from the matching guide source + rules + authorized synthetic/public projection. The actual live guide generator reads installed plugin versions/config metadata and campaign state; a clean checkout is not by itself a complete world/ledger fixture. The archive includes private runtime state, so it must stay out of Git and be encrypted before approved off-host storage.
