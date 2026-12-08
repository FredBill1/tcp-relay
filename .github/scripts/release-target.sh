#!/usr/bin/env bash
set -euo pipefail

source_sha=${SOURCE_SHA:-${GITHUB_SHA:-}}
release_id=${RELEASE_ID:-}
release_tag=

if [[ ! "$source_sha" =~ ^[0-9a-f]{40}$ ]]; then
    echo "::error::Provide a full source commit SHA."
    exit 1
fi

if [[ -n "$release_id" ]]; then
    if [[ ! "$release_id" =~ ^[1-9][0-9]*$ || -z "${SOURCE_SHA:-}" ]]; then
        echo "::error::Publishing requires a Release ID and source commit SHA."
        exit 1
    fi
    release=$(gh api "repos/$GITHUB_REPOSITORY/releases/$release_id")
    if ! jq -e --arg id "$release_id" \
          '(.id | tostring) == $id and .draft == false and .immutable != true' \
          <<< "$release" >/dev/null; then
        echo "::error::The Release must be published and allow asset uploads."
        exit 1
    fi
    release_tag=$(jq -er '.tag_name | strings | select(length > 0)' <<< "$release")
    ref=$(jq -rn --arg name "refs/tags/$release_tag" '$name | @uri')
    tagged_sha=$(gh api "repos/$GITHUB_REPOSITORY/commits/$ref" --jq .sha)
    if [[ "$tagged_sha" != "$source_sha" ]]; then
        echo "::error::The Release tag does not point to the requested commit."
        exit 1
    fi
else
    gh api "repos/$GITHUB_REPOSITORY/commits/$source_sha" --silent
fi

{
    printf 'source_sha=%s\n' "$source_sha"
    printf 'release_id=%s\n' "$release_id"
    printf 'release_tag=%s\n' "$release_tag"
} >> "$GITHUB_OUTPUT"
