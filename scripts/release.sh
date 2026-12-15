#!/usr/bin/env bash
# scripts/release.sh <version> [--go | --rerun] — release Loquilis to Maven Central as com.plusauri:loquilis-model, -agents, -store and -views.
#
# Dry run by default: checks the tree and Central, then prints what --go would do. With --go it does it
# all from this terminal: no GitHub page, no Central Portal. The release environment still gates the
# job; this script is the approval, given as the account gh is signed in with (one of the environment's
# reviewers). The tag's run uploads and publishes in one step (publishAndReleaseToMavenCentral), so
# nothing waits at "validated" in the Portal.
#
# --rerun: the tag is out but its run failed before the upload (a flaky test, say). It re-runs the failed
# job, approves, watches and waits, as --go does, committing and tagging nothing.
#
# A version on Central is permanent: the local tests run before anything is pushed, and CI runs them
# again before the upload.
#
# The same script lives in ui-kit and loquilis; only the block after `set` differs.
set -euo pipefail

REPO=loquilis
GROUP=com.plusauri
VERSION_SED='^val loquilisVersion = "\(.*\)"$'
version_line() { echo "val loquilisVersion = \"$1\""; }
TESTS=":loquilis-model:jvmTest :loquilis-agents:jvmTest :loquilis-store:jvmTest :loquilis-views:jvmTest :app:jvmTest"
ARTIFACTS=(loquilis-model loquilis-model-jvm loquilis-agents loquilis-agents-jvm loquilis-store loquilis-store-jvm loquilis-views loquilis-views-jvm)

# ---- Everything below is the same in ui-kit and loquilis; only the block above differs. ----

go=false
rerun=false
version=""
for arg in "$@"; do
  case "$arg" in
    --go) go=true ;;
    --rerun) rerun=true ;;
    -h|--help) sed -n '2,/^set -euo/p' "$0" | sed 's/^# \{0,1\}//; /^set -euo/d'; exit 0 ;;
    -*) echo "unknown flag: $arg" >&2; exit 2 ;;
    *) version="$arg" ;;
  esac
done
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "usage: scripts/release.sh <major.minor.patch> [--go | --rerun]" >&2; exit 2; }

root="$(git -C "$(dirname "$0")/.." rev-parse --show-toplevel)"
tag="v$version"
say() { printf '\n▶ %s\n' "$*"; }
fail() { printf '\n✗ %s\n' "$*" >&2; exit 1; }
pom_url() { local a="$1"; echo "https://repo1.maven.org/maven2/${GROUP//.//}/$a/$version/$a-$version.pom"; }

find_run() {
  run=""
  for _ in $(seq 1 60); do
    run="$(gh run list -R "plusauri/$REPO" --workflow release.yml --event push --limit 10 \
      --json databaseId,headBranch --jq ".[] | select(.headBranch == \"$tag\") | .databaseId" | head -1)"
    [ -n "$run" ] && return 0; sleep 5
  done
  fail "no Release run found for $tag"
}

# --rerun: the tag is pushed but its run failed before the upload (a flaky test, say). Re-run the
# failed job, then approve, watch and wait as --go does. Nothing is committed or tagged.
if $rerun; then
  git -C "$root" fetch --quiet --tags origin
  git -C "$root" rev-parse -q --verify "refs/tags/$tag" >/dev/null || fail "tag $tag does not exist: use --go"
  find_run
  say "Re-running the failed job of run $run"
  gh run rerun "$run" -R "plusauri/$REPO" --failed
fi

if ! $rerun; then
say "Checking $REPO before releasing $version"
[ "$(git -C "$root" branch --show-current)" = main ] || fail "not on main"
git -C "$root" fetch --quiet --tags origin main
git -C "$root" merge-base --is-ancestor origin/main HEAD || fail "origin/main has commits this main lacks: pull first"
[ -z "$(git -C "$root" status --porcelain)" ] || fail "uncommitted changes: commit them with their own message first (the release commit only sets the version)"
git -C "$root" rev-parse -q --verify "refs/tags/$tag" >/dev/null && fail "tag $tag already exists"
for a in "${ARTIFACTS[@]}"; do
  [ "$(curl -s -o /dev/null -w '%{http_code}' "$(pom_url "$a")")" = 200 ] && fail "$a $version is already on Maven Central"
done
current="$(sed -n "s/$VERSION_SED/\1/p" "$root/build.gradle.kts")"
echo "  build.gradle.kts says $current; the release is $version."
ahead="$(git -C "$root" log --oneline origin/main..HEAD)"
[ -n "$ahead" ] && { echo "  Not yet pushed, goes out with the release:"; echo "$ahead" | sed 's/^/    /'; }

if ! $go; then
  cat <<PLAN

Dry run. With --go this would:
  1. set the version to $version and run the tests: $TESTS
  2. commit "release: $version" (the version line only) and push main
  3. tag $tag and push it, which starts the Release workflow
  4. approve the run's wait for the release environment, as $(gh api user --jq .login)
  5. watch the run: CI tests, then the upload and publish to Maven Central
  6. wait until every artifact answers on repo1.maven.org: ${ARTIFACTS[*]}
A version on Central is permanent.
PLAN
  exit 0
fi

say "Setting the version to $version and running the tests"
sed -i.bak "s/$VERSION_SED/$(version_line "$version")/" "$root/build.gradle.kts" && rm "$root/build.gradle.kts.bak"
[ "$(sed -n "s/$VERSION_SED/\1/p" "$root/build.gradle.kts")" = "$version" ] || fail "could not set the version"
(cd "$root" && ./gradlew -q $TESTS) || fail "tests failed; nothing was committed or tagged"

say "Committing and pushing main"
git -C "$root" add build.gradle.kts
git -C "$root" diff --cached --quiet || git -C "$root" commit -q -m "release: $version"
git -C "$root" push -q origin main

say "Tagging $tag"
git -C "$root" tag -a "$tag" -m "$REPO $version"
git -C "$root" push -q origin "$tag"

say "Finding the Release run for $tag"
find_run
fi
echo "  run $run: https://github.com/plusauri/$REPO/actions/runs/$run"

say "Approving the release environment"
for _ in $(seq 1 60); do
  envs="$(gh api "repos/plusauri/$REPO/actions/runs/$run/pending_deployments" --jq '[.[] | select(.current_user_can_approve) | .environment.id] | join(" ")')"
  [ -n "$envs" ] && break; sleep 5
done
[ -n "$envs" ] || fail "the run never waited for approval (or this account cannot approve it)"
args=(); for e in $envs; do args+=(-F "environment_ids[]=$e"); done
gh api -X POST "repos/plusauri/$REPO/actions/runs/$run/pending_deployments" "${args[@]}" \
  -f state=approved -f comment="scripts/release.sh $version" >/dev/null
echo "  approved"

say "Watching the run"
gh run watch "$run" -R "plusauri/$REPO" --exit-status --interval 15 >/dev/null || fail "the Release run failed: gh run view $run -R plusauri/$REPO --log-failed"
echo "  green"

say "Waiting for Maven Central (usually 10 to 30 minutes)"
for _ in $(seq 1 120); do
  missing=()
  for a in "${ARTIFACTS[@]}"; do
    [ "$(curl -s -o /dev/null -w '%{http_code}' "$(pom_url "$a")")" = 200 ] || missing+=("$a")
  done
  [ ${#missing[@]} -eq 0 ] && { say "$REPO $version is on Maven Central"; exit 0; }
  echo "  $(date +%H:%M) waiting on: ${missing[*]}"; sleep 30
done
fail "not on repo1 after an hour; check https://central.sonatype.com/publishing/deployments (in Brave)"
