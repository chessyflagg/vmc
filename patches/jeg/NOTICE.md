# NOTICE / Attribution

`SF_JustEnoughGuide2.1.78-p4-fix.jar` is a modified build of **SF_JustEnoughGuide**
(official tag `v2.1.78`), upstream repository: https://github.com/wickidcow/SF_JustEnoughGuide
(authors per `plugin.yml`: balugaq, wickidcow).

- License: **GNU General Public License v3.0 only (GPL-3.0-only)**.
  The upstream source file `RecipeCompletionUtils.java` retained in this directory
  carries the GPLv3 copyright/license header:
  `Copyright (c) 2024-2026 balugaq`, GPL version 3.
  Full license text: https://www.gnu.org/licenses/gpl-3.0.txt
- Upstream source file (unmodified download): `RecipeCompletionUtils.java`
  SHA-256 `c33479ce8145ec13f12dd1a4590eb0e3977e6dce7ec237b195e43efe5b95923d`.
- Upstream jar (unmodified): `SF_JustEnoughGuide2.1.78.jar`
  SHA-256 `4a82fc85365c140283a98ebeb89ae3ae41ad563f7f2728acffeddfb358eaed8d`.

## Modifications

Only the following jar entries differ from the upstream v2.1.78 jar:

1. `com/balugaq/jeg/utils/RecipeCompletionUtils.class` — compiled from
   `patched-src/com/balugaq/jeg/utils/RecipeCompletionUtils.java`, which is
   `RecipeCompletionUtils.java` plus the unified diff `JEG-2.1.78-p4.patch`
   (container/session guard in `completeRecipeWithGuide`, ordered
   `maxCraftable` index-to-index alignment with safe handling of blank /
   unsupported choices, safe unordered batch template handling, and
   `maxCraftableUnordered` binary-search lower bound).
2. `plugin.yml` — `version` set to `2.1.78-p4-fix`.

The patched source remains under GPL-3.0-only; redistribution must comply
with the GPLv3 (source availability and same license).
