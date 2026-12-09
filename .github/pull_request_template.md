## What changed

<!-- What does this PR add or fix, and why? -->

## Checks

- [ ] `mvn -B verify` passes locally (no `clean` needed)
- [ ] New or changed checks are in `docs/CHECKS.md` and under `checks.<id>` in `config.yml`
- [ ] New checks are marked experimental and ship with `options.log-only: true` until calibrated
- [ ] No new Maven dependency and no NMS/Bukkit-version-specific code without a compat path
- [ ] No git history rewriting, no deletes or renames outside this change
