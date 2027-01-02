#!/usr/bin/env bash
# Stage the release Maven tree locally from matching graal, graaljs and graalpython checkouts.
set -euo pipefail
exec python3 "$(dirname "$0")/bazel-release.py" --maven-only "${1:?version}" linux-amd64 "${2:?repo-dir}"
