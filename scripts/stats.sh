#!/usr/bin/env bash
# Verso traction check. Requires `gh` authenticated with push access.
set -e

REPO="${REPO:-arkenoi/verso}"

echo "== $REPO =="
gh repo view "$REPO" --json stargazerCount,forkCount,watchers,issues,createdAt \
    --jq '"⭐ \(.stargazerCount)   forks \(.forkCount)   watchers \(.watchers.totalCount)   open issues \(.issues.totalCount)   created \(.createdAt[:10])"'

echo ""
echo "== Release downloads =="
gh api "repos/$REPO/releases" --jq '
    .[] | "  \(.tag_name)   \(.published_at[:10])   "
        + ([.assets[] | "\(.name) ×\(.download_count)"] | join("  "))'

TOTAL=$(gh api "repos/$REPO/releases" --jq '[.[] | .assets[].download_count] | add // 0')
echo "  --- total: $TOTAL"

echo ""
echo "== Traffic (last 14 days) =="
CLONES=$(gh api "repos/$REPO/traffic/clones" 2>/dev/null || echo '{}')
VIEWS=$(gh api "repos/$REPO/traffic/views" 2>/dev/null || echo '{}')
echo "  clones:  $(echo "$CLONES" | jq -r '"\(.count // 0) total, \(.uniques // 0) unique"')"
echo "  views:   $(echo "$VIEWS"  | jq -r '"\(.count // 0) total, \(.uniques // 0) unique"')"

echo ""
echo "== Top referrers =="
gh api "repos/$REPO/traffic/popular/referrers" 2>/dev/null \
    | jq -r '.[] | "  \(.referrer)   \(.count) (\(.uniques) unique)"' \
    || echo "  (no data yet)"

echo ""
echo "== Top paths =="
gh api "repos/$REPO/traffic/popular/paths" 2>/dev/null \
    | jq -r '.[] | "  \(.path)   \(.count) (\(.uniques) unique)"' \
    || echo "  (no data yet)"
