#!/usr/bin/env bash
set -euo pipefail

fail() { printf 'PUBLISH_REF_REJECTED: %s\n' "$1" >&2; exit 1; }
[[ "${CI_PIPELINE_SOURCE:-}" != merge_request_event ]] || fail MERGE_REQUEST
[[ "$(git rev-parse HEAD)" == "${CI_COMMIT_SHA:?}" ]] || fail CHECKOUT_MISMATCH

if [[ -n "${CI_COMMIT_TAG:-}" ]]; then
    [[ "${CI_COMMIT_REF_PROTECTED:-}" == true ]] || fail UNPROTECTED_TAG
else
    [[ -n "${CI_COMMIT_BRANCH:-}" && "$CI_COMMIT_BRANCH" == "${CI_DEFAULT_BRANCH:?}" ]] || fail NON_MAIN_BRANCH
fi

# 与后续 deploy 使用同一 checkout、Maven 环境及根 revision；不接受另传的待发布版本。
artifact_version=$(mvn --settings "${MAVEN_DEPLOY_SETTINGS_XML:?}" -B -q -N -Dstyle.color=never \
    help:evaluate -Dexpression=project.version -DforceStdout)
[[ "$artifact_version" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[A-Za-z0-9][A-Za-z0-9.-]*)?$ ]] || fail INVALID_EFFECTIVE_VERSION

if [[ -n "${CI_COMMIT_TAG:-}" ]]; then
    [[ "$artifact_version" != *SNAPSHOT* ]] || fail SNAPSHOT_RELEASE_TAG
    [[ "$CI_COMMIT_TAG" == "v$artifact_version" ]] || fail TAG_VERSION_MISMATCH
    tag_commit=$(git rev-parse --verify "refs/tags/$CI_COMMIT_TAG^{commit}" 2>/dev/null) || fail TAG_REF_UNAVAILABLE
    [[ "$tag_commit" == "$CI_COMMIT_SHA" ]] || fail TAG_COMMIT_MISMATCH
    git fetch --no-tags origin "${CI_DEFAULT_BRANCH:?}" >/dev/null 2>&1 || fail MAIN_REF_UNAVAILABLE
    git merge-base --is-ancestor "$CI_COMMIT_SHA" FETCH_HEAD || fail TAG_NOT_ON_MAIN
fi
printf 'Publish ref verified: %s (%s)\n' "${CI_COMMIT_TAG:-$CI_COMMIT_BRANCH}" "$artifact_version"
