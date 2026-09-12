#!/usr/bin/env bash
set -euo pipefail

# 使用临时仓库验证真实 ancestry；Maven 仅替换为返回受控有效版本的外部依赖。
script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
guard="$script_dir/verify_publish_ref.sh"
test_dir=$(mktemp -d)
trap 'rm -rf -- "$test_dir"' EXIT
mkdir -p "$test_dir/bin"
cat > "$test_dir/bin/mvn" <<'MVN'
#!/usr/bin/env bash
printf '%s\n' "$NEBULA_TEST_VERSION"
MVN
chmod +x "$test_dir/bin/mvn"
export PATH="$test_dir/bin:$PATH"
git init -q --bare --initial-branch=main "$test_dir/origin.git"
git clone -q "$test_dir/origin.git" "$test_dir/work" 2>/dev/null
cd "$test_dir/work"
git config user.name 'CI guard test'
git config user.email 'ci-guard@example.invalid'
printf 'baseline\n' > version.txt
git add version.txt
git commit -qm 'test: baseline'
git push -q origin main
baseline=$(git rev-parse HEAD)
git tag v2.1.3

run_case() {
    local label=$1 expected=$2 branch=$3 tag=$4 protected=$5 version=$6 commit=$7 source=$8
    local status=0
    CI_DEFAULT_BRANCH=main CI_COMMIT_BRANCH="$branch" CI_COMMIT_TAG="$tag" CI_COMMIT_REF_PROTECTED="$protected" \
        CI_COMMIT_SHA="$commit" CI_PIPELINE_SOURCE="$source" MAVEN_DEPLOY_SETTINGS_XML=unused \
        NEBULA_TEST_VERSION="$version" bash "$guard" > "$test_dir/output" 2>&1 || status=$?
    if [[ "$expected" == allow && "$status" != 0 ]] || [[ "$expected" == deny && "$status" == 0 ]]; then
        printf 'FAIL %s (exit=%s)\n' "$label" "$status" >&2
        cat "$test_dir/output" >&2
        exit 1
    fi
    printf 'PASS %s\n' "$label"
}

run_case main_snapshot allow main '' true 2.1.3-SNAPSHOT "$baseline" push
run_case feature_denied deny feature/task '' false 2.1.3-SNAPSHOT "$baseline" push
run_case mr_denied deny main '' true 2.1.3 "$baseline" merge_request_event
run_case release_tag allow '' v2.1.3 true 2.1.3 "$baseline" push
run_case unprotected_tag deny '' v2.1.3 false 2.1.3 "$baseline" push
run_case snapshot_tag deny '' v2.1.3-SNAPSHOT true 2.1.3-SNAPSHOT "$baseline" push
run_case wrong_coordinate deny '' v2.1.4 true 2.1.3 "$baseline" push
run_case missing_tag_ref deny '' v2.1.5 true 2.1.5 "$baseline" push
run_case wrong_checkout deny '' v2.1.3 true 2.1.3 0000000000000000000000000000000000000000 push

git checkout -qb feature/unmerged
printf 'unmerged\n' >> version.txt
git add version.txt
git commit -qm 'test: unmerged change'
git tag v2.1.3-unmerged
run_case tag_outside_main deny '' v2.1.3-unmerged true 2.1.3-unmerged "$(git rev-parse HEAD)" push
