#!/usr/bin/env bash
# Decide which seeds one job of a library simulation run (docs/SIMULATION.md) covers, and write
# them as step outputs for simulation.yml: `first`, `seeds`, `steps` and `budget` (minutes).
#
# A run's SEEDS seeds are split into BLOCKS consecutive blocks, one per job of the workflow's
# matrix; this job takes block BLOCK (1-based). The first blocks take one seed more when SEEDS does
# not divide evenly, and a block can be empty (fewer seeds than jobs).
#
# A run takes its inputs. With FIRST_SEED empty it takes the day's block: SEEDS seeds from
# 1000 + (days since the epoch) * SEEDS, so a run on a later day covers fresh seeds, and the seeds CI
# runs on every push (1..10) are left to it. Two runs on one day with the same SEEDS repeat the block.
#
# There is no cap on SEEDS * STEPS: each job runs under a time budget (npn.sim.budgetMinutes), and
# the run's summary says how many seeds ran.
set -euo pipefail

seeds="${SEEDS:?}"
steps="${STEPS:?}"
first="${FIRST_SEED:-}"
budget="${BUDGET_MINUTES:?}"
block="${BLOCK:?}"
blocks="${BLOCKS:?}"

# Checked before any arithmetic: bash evaluates a variable's text as an expression there.
for value in "$seeds" "$steps" "$budget" "$block" "$blocks" ${first:+"$first"}; do
  if ! [[ "$value" =~ ^[0-9]+$ ]]; then
    echo "Not a whole number: '$value'" >&2
    exit 1
  fi
done
# Base 10 even with a leading zero, which arithmetic would otherwise read as octal.
seeds=$(( 10#$seeds ))
steps=$(( 10#$steps ))
budget=$(( 10#$budget ))
block=$(( 10#$block ))
blocks=$(( 10#$blocks ))
if (( blocks < 1 || block < 1 || block > blocks )); then
  echo "Block $block of $blocks does not exist" >&2
  exit 1
fi

if [[ -z "$first" ]]; then
  day=$(( $(date -u +%s) / 86400 ))
  first=$(( 1000 + day * seeds ))
else
  first=$(( 10#$first ))
fi

# Blocks 1..extra take base + 1 seeds, the rest base.
base=$(( seeds / blocks ))
extra=$(( seeds % blocks ))
index=$(( block - 1 ))
if (( index < extra )); then
  mine=$(( base + 1 ))
  offset=$(( index * (base + 1) ))
else
  mine=$base
  offset=$(( extra * (base + 1) + (index - extra) * base ))
fi
start=$(( first + offset ))

if (( mine == 0 )); then
  echo "Block $block of $blocks: no seeds (the run has $seeds)"
else
  echo "Block $block of $blocks: seeds $start..$(( start + mine - 1 )), $steps steps each" \
    "(the run: $first..$(( first + seeds - 1 )))"
fi
{
  echo "first=$start"
  echo "seeds=$mine"
  echo "steps=$steps"
  echo "budget=$budget"
} >> "${GITHUB_OUTPUT:?}"
