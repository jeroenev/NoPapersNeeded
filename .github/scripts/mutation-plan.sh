#!/usr/bin/env bash
# Decides what one mutation.yml run does, from its inputs (SINCE, CLASSES, PACKAGES, BASE, COMMIT):
# which commit it measures, over how many shards, and which commit it compares with. Writes them to
# $GITHUB_OUTPUT, and what will not be compared to the run's summary.
set -euo pipefail

# About 140 minutes of mutating and 7 of setting up per job: six jobs take about half an hour, and
# a branch's run, its baseline's and another branch's still fit the 20 jobs GitHub runs at once.
readonly SHARDS='["1/6","2/6","3/6","4/6","5/6","6/6"]'

commit=${COMMIT:-$GITHUB_SHA}
base='' shards=$SHARDS artifact=mutation-report-$commit

say() { echo "$*" | tee -a "$GITHUB_STEP_SUMMARY"; }
refuse() {
    say "$*"
    exit 1
}

# The commit's own build code does the splitting.
can_split() { git cat-file -e "$1:core/mutation/costs.tsv" 2>/dev/null; }

[[ $commit =~ ^[0-9a-f]{40}$ ]] || refuse "commit must be a full SHA, not '$commit'."
if [[ -n $SINCE$CLASSES$PACKAGES ]]; then
    [[ -z $BASE$COMMIT ]] || refuse "base and commit are for full runs, without since, classes or packages."
    artifact=mutation-report-partial
    # A few classes are done sooner than several jobs are set up.
    [[ -n $PACKAGES && -z $SINCE$CLASSES ]] || shards='["1/1"]'
    say "Part of the code only: compared with nothing, and no measurement of the packages' score."
else
    [[ -z $COMMIT || -z $BASE ]] || refuse "commit only measures: it takes no base."
    can_split "$commit" || refuse "$commit is from before mutation runs were split: rebase on develop."
    if [[ -n $BASE ]]; then
        base=$(git rev-parse --verify --quiet "$BASE^{commit}" ||
            git rev-parse --verify --quiet "origin/$BASE^{commit}") || refuse "No such base: '$BASE'."
        [[ $base != "$commit" ]] || refuse "The base is the commit itself: nothing to compare."
    elif [[ -z $COMMIT && $GITHUB_REF != refs/heads/develop && $GITHUB_REF != refs/heads/main ]]; then
        base=$(git merge-base origin/develop "$commit")
        # A branch without commits of its own is develop as it was.
        [[ $base != "$commit" ]] || base=''
    fi
    if [[ -n $base ]]; then
        can_split "$base" || refuse "NOT COMPARED: the base $base is from before mutation runs were split: rebase on develop."
        say "Measuring $commit and comparing it with $base."
    else
        measured=$(bash .github/scripts/mutation-baseline.sh find "$commit")
        if [[ -n $measured ]]; then
            shards=''
            say "Run $measured already measured $commit: nothing to do. Nothing was compared."
        else
            say "Measuring $commit, as a baseline for others. Nothing is compared."
        fi
    fi
fi

{
    echo "commit=$commit"
    echo "base=$base"
    echo "shards=$shards"
    echo "artifact=$artifact"
} >>"$GITHUB_OUTPUT"
