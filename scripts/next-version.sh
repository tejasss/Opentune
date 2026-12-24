#!/usr/bin/env bash
# Decides the next semantic version from commit messages since the latest v* tag, the same
# way TejasCoditas/Aura-Music's .github/scripts/next_version.sh reads them (the keywords are the
# same; this one reads every commit since the tag rather than only the newest).
#
# Keywords (matched case-insensitively; highest bump wins):
#   major: "BREAKING CHANGE", "breaking:", a "!" before the colon (feat!: ...), or "[release major]"
#   minor: subject starts with feat / feature / add / new / implement, or "[release minor]"
#   patch: subject starts with fix / bug / hotfix / patch / perf / refactor / improve / update /
#          revert, or "[release patch]"
#   skip:  "[skip release]" / "[skip ci]" anywhere in the triggering commit, or no keyword matched
#
# Every commit since the latest v* tag is read, not only the newest: a keyword in any of them
# releases, so a merge commit ("Merge pull request #12 ...") or a trailing docs/chore commit on
# top of a feature doesn't hide it. The highest bump among them wins, and the commits without a
# keyword ship alongside. Only "[skip release]" / "[skip ci]" on the commit at HEAD (the release
# commit itself carries it) stops a release.
#
# Knows nothing of this repository beyond its git history and its v*-tag convention, so it works
# unchanged for any project that tags releases "vX.Y.Z".
#
# Outputs (to $GITHUB_OUTPUT if set, else stdout): release=true|false, version=X.Y.Z,
# bump=major|minor|patch, previous_tag
set -euo pipefail

last_tag=$(git tag --list 'v[0-9]*' --sort=-v:refname | head -n1 || true)
if [ -n "$last_tag" ]; then
  range="${last_tag}..HEAD"
  base="${last_tag#v}"
else
  range="HEAD"
  base="0.0.0"
fi

subjects=$(git log --format='%s' $range)
bodies=$(git log --format='%B' $range)
head_msg=$(git log -1 --format='%B')

emit() {
  if [ -n "${GITHUB_OUTPUT:-}" ]; then
    echo "$1" >> "$GITHUB_OUTPUT"
  else
    echo "$1"
  fi
}

if [ -z "$subjects" ] || echo "$head_msg" | grep -qiE '\[skip (release|ci)\]'; then
  emit "release=false"
  emit "previous_tag=$last_tag"
  exit 0
fi

bump=""
if echo "$bodies" | grep -qiE 'BREAKING[ -]CHANGE|\[release major\]' || echo "$subjects" | grep -qE '^[A-Za-z]+(\([^)]*\))?!:'; then
  bump=major
elif echo "$bodies" | grep -qiE '\[release minor\]' || echo "$subjects" | grep -qiE '^(feat|feature|add|new|implement)\b'; then
  bump=minor
elif echo "$bodies" | grep -qiE '\[release patch\]' || echo "$subjects" | grep -qiE '^(fix|bug|hotfix|patch|perf|refactor|improve|update|revert)\b'; then
  bump=patch
fi

if [ -z "$bump" ]; then
  emit "release=false"
  emit "previous_tag=$last_tag"
  exit 0
fi

IFS=. read -r maj min pat <<< "$base"
case "$bump" in
  major) maj=$((maj + 1)); min=0; pat=0 ;;
  minor) min=$((min + 1)); pat=0 ;;
  patch) pat=$((pat + 1)) ;;
esac
version="${maj}.${min}.${pat}"

emit "release=true"
emit "version=$version"
emit "bump=$bump"
emit "previous_tag=$last_tag"
