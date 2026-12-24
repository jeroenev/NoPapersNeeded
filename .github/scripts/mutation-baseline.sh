#!/usr/bin/env bash
# The full mutation report of one commit, shared by every run that needs it (mutation.yml,
# docs/MUTATION_TESTING.md). A complete measurement uploads the artifact `mutation-report-<commit>`,
# whichever branch it ran on, so a commit is measured once.
#
#   mutation-baseline.sh find <commit>        prints the run that holds the report, or nothing
#   mutation-baseline.sh wait <commit> <ref>  the same, but waits for a run measuring the commit and
#                                             starts one (the workflow as of <ref>) when there is none
#   mutation-baseline.sh download <run> <commit> <dir>
#
# `wait` fails when the measurement does, so a comparison never goes on without a baseline. Needs gh,
# GH_REPO, and a token that reads Actions; `wait` needs one that can start a workflow.
set -euo pipefail

command=$1
workflow=.github/workflows/mutation.yml

# Any workflow can upload an artifact of this name, a fork's pull request included: only a
# mutation.yml run started in this repository counts.
find_run() {
    local commit=$1 runs run origin
    runs=$(gh api "repos/{owner}/{repo}/actions/artifacts?name=mutation-report-$commit&per_page=100" \
        --jq '.artifacts[] | select(.expired | not)
              | select(.workflow_run.head_repository_id == .workflow_run.repository_id)
              | .workflow_run.id') || return 1
    for run in $runs; do
        origin=$(gh api "repos/{owner}/{repo}/actions/runs/$run" --jq '"\(.event) \(.path)"') || return 1
        if [[ $origin == "workflow_dispatch $workflow"* ]]; then
            echo "$run"
            return
        fi
    done
}

# The unfinished runs measuring the commit for others, by the title mutation.yml gives them.
measuring() {
    gh run list --workflow mutation.yml --event workflow_dispatch --limit 100 --json databaseId,displayTitle,status \
        --jq ".[] | select(.status != \"completed\" and .displayTitle == \"Mutation baseline $1\") | .databaseId"
}

case $command in
find)
    find_run "$2"
    ;;
download)
    gh run download "$2" --name "mutation-report-$3" --dir "$4"
    ;;
wait)
    commit=$2 ref=$3
    started=0 idle=0 poll=${MUTATION_POLL_SECONDS:-60}
    # Longer than a measurement that first waits for free runners; the job's own limit is above it.
    deadline=$((SECONDS + ${MUTATION_WAIT_MINUTES:-170} * 60))
    while ((SECONDS < deadline)); do
        # A request that fails says nothing about the commit: ask again rather than start a run.
        if ! run=$(find_run "$commit") || ! active=$(measuring "$commit"); then
            sleep "$poll"
            continue
        fi
        if [[ -n $run ]]; then
            echo "Commit $commit was measured by run $run." >&2
            echo "$run"
            exit 0
        fi
        if [[ -n $active ]]; then
            idle=0
        elif ((started == 0)); then
            echo "No run measures $commit yet: starting one." >&2
            gh workflow run mutation.yml --ref "$ref" -f "commit=$commit" >&2
            started=1
        else
            # A new run takes a moment to be listed, and so does a finished one's artifact.
            idle=$((idle + 1))
            if ((idle >= 5)); then
                echo "The measurement of $commit ended without a report: see the run \"Mutation baseline $commit\"." >&2
                exit 1
            fi
        fi
        sleep "$poll"
    done
    echo "Gave up waiting for the measurement of $commit. Once it is done, start this run again: it will be reused." >&2
    exit 1
    ;;
*)
    echo "Unknown command: $command" >&2
    exit 2
    ;;
esac
