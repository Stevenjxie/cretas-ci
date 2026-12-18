#!/usr/bin/env bash
# B079 must be selected exactly once with the disposable PostgreSQL environment.
set -euo pipefail
cd "$(dirname "$0")/../.."
test_class=com.cretas.aims.security.AccountSecurityPostgresContractTest
shards=$(python3 -c 'import sys; sys.path.insert(0, "scripts/ci"); import java_nightly; print(java_nightly.N)')
hits=0
for ((i=0; i<shards; i++)); do
    selection=$(SHARD="$i" python3 scripts/ci/java_nightly.py select)
    while IFS='=' read -r lane names; do
        IFS=, read -ra classes <<< "${names%$'\r'}"
        for name in "${classes[@]}"; do
            [[ "$name" == "$test_class" ]] || continue
            if [[ "$lane" != NIGHTLY_PG_TESTS ]]; then
                echo "$test_class incorrectly selected in $lane on shard $i" >&2
                exit 1
            fi
            echo "$test_class selected in $lane on shard $i"
            hits=$((hits+1))
        done
    done <<< "$selection"
done
if [[ "$hits" != 1 ]]; then
    echo "Expected one PG selection for $test_class across $shards shards, got $hits" >&2
    exit 1
fi
