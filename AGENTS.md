# AGENTS.md

## Orientation
- GraalVM is split into `compiler/`, `espresso/`, `espresso-compiler-stub/`, `espresso-shared/`, `regex/`, `sdk/`, `substratevm/`, `sulong/`, `tools/`, `truffle/`, `visualizer/`, `vm/`, `wasm/`, and `web-image/`.
- Read the local `AGENTS.md` or `README.md` for the suite you change.

## Issue tracking
- Use [GitHub Issues](https://github.com/elide-dev/graal/issues) for this fork. Use `gh issue view NUMBER --repo elide-dev/graal` to read an issue. Keep cross-repository references qualified, such as `elide-dev/graaljs#204`.
- Track work and link pull requests on GitHub. Leave upstream Jira references in existing source and history intact.

## Build & Quality
- Use Bazel remote execution (RBE) for builds and tests. Set `GRAAL_BAZEL_REMOTE=rbe` and pass `--spawn_strategy=remote --noremote_local_fallback`. If an action cannot run remotely, fix its declared inputs or report the blocker. Do not build locally. Run `bazelisk` from the repository root so the pinned Bazel version and `ci/elide/bin/bazel` select the live checkout. Follow this workflow even when suite guides show upstream `mx` commands.
- Use `bazelisk query 'tests(//graal:test)'` to discover tests. Run the narrowest relevant targets first, such as `bazelisk test @graal//truffle:sl.test.Fibonacci`. Use `bazelisk build //graal:build` for the component build.
- Keep generated files in the Bazel output tree. Keep experiments and logs in a persistent, task-specific directory under `/build/caches/graal`. Use a subdirectory there for `TMPDIR` and keep source changes in Git worktrees under `/build/worktrees`. Do not store work in `/tmp`. Unset `MX_ALT_OUTPUT_ROOT` before using the launcher so the graph generator can resolve generated sources relative to each suite.
- If a required check lacks a Bazel target, report the gap and state what you ran. Keep any explicitly requested upstream builds and style checks serialized in a shared workspace.

## Docs
- Documentation sources live under `docs/`. Update the matching page for user-facing changes.
- When working on documentation or editing Markdown files, consult `docs/AGENTS.md` for GraalVM documentation terminology, style, and Markdown conventions.
- Apply `docs/AGENTS.md` to new or modified content only; do not refactor existing documentation in bulk just to match it.

## Before Submitting
- [ ] Check formatting and style for changed files.
- [ ] Confirm the relevant Bazel build and tests pass. Record the targets and any skips.
- [ ] Verify documentation updates are included when behavior changes.
- [ ] Flag and ask for extra permission for changes related to security (e.g., touching cryptographic code).
