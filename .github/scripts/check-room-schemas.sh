#!/usr/bin/env bash
# Fails when compiling re-exported a Room schema that differs from the committed one in core/schemas:
# a schema change whose export was not committed. ci.yml runs it after each job that compiles core.
set -euo pipefail

changes="$(git status --porcelain -- core/schemas)"
if [ -n "$changes" ]; then
    echo "::error::Room schema exports differ from the committed ones; commit core/schemas:"
    echo "$changes"
    git diff -- core/schemas
    exit 1
fi
