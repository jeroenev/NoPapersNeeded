#!/usr/bin/env bash
# Downloads the report of the last successful full mutation.yml run (the default packages, whose
# report is the `mutation-report` artifact) on develop, else on main, into $1, for
# :core:compareMutationScore (docs/MUTATION_TESTING.md). A full run on a feature branch measures
# that branch's code, so it is never the baseline. Leaves $1 without a mutations.xml, and says why,
# when there is no such run or its report has expired. Needs gh with a token that can read the
# Actions runs and artifacts.
set -euo pipefail

dest=$1
for branch in develop main; do
    runs=$(gh run list --workflow mutation.yml --branch "$branch" --status success --limit 30 \
        --json databaseId --jq ".[] | select(.databaseId != ${GITHUB_RUN_ID:-0}) | .databaseId")
    for run in $runs; do
        # A partial run has no `mutation-report`, and an old one's has expired: try the next.
        if gh run download "$run" --name mutation-report --dir "$dest" 2>/dev/null; then
            echo "Comparing with run $run, on $branch."
            exit 0
        fi
    done
done
echo "No earlier full mutation run on develop or main with its report still there; nothing to compare with."
