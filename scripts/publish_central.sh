#!/usr/bin/env bash
# Upload one immutable release and wait for Central publication before making the GitHub release.
set -euo pipefail
: "${CENTRAL_USERNAME:?Configure CENTRAL_USERNAME}"
: "${CENTRAL_TOKEN:?Configure CENTRAL_TOKEN}"
: "${CENTRAL_BUNDLE:?Set CENTRAL_BUNDLE}"
: "${RELEASE_VERSION:?Set RELEASE_VERSION}"
[[ -f "$CENTRAL_BUNDLE" ]]
auth=$(printf '%s:%s' "$CENTRAL_USERNAME" "$CENTRAL_TOKEN" | base64 -w0)
if [[ "${GITHUB_ACTIONS:-}" == true ]]; then
  printf '::add-mask::%s\n' "$auth"
fi
# Do not retry this POST automatically: a lost response may still have created a deployment.
id=$(curl --fail-with-body --silent --show-error --max-time 180 \
  --header "Authorization: Bearer $auth" \
  --form "bundle=@$CENTRAL_BUNDLE;type=application/zip" \
  "https://central.sonatype.com/api/v1/publisher/upload?publishingType=AUTOMATIC&name=release-$RELEASE_VERSION")
[[ "$id" =~ ^[0-9a-fA-F-]{36}$ ]] || { echo "Invalid Central deployment ID" >&2; exit 1; }
echo "Central deployment: $id"
if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
  printf 'Central deployment: %s\n' "$id" >> "$GITHUB_STEP_SUMMARY"
fi
for ((i=0; i<120; i++)); do
  status=$(curl --fail-with-body --silent --show-error --max-time 60 --retry 3 \
    --header "Authorization: Bearer $auth" --request POST \
    "https://central.sonatype.com/api/v1/publisher/status?id=$id")
  state=$(jq -er '.deploymentState' <<< "$status")
  echo "Deployment $id: $state"
  case "$state" in
    PUBLISHED) exit 0 ;;
    FAILED) jq '.errors' <<< "$status" >&2; exit 1 ;;
    PENDING|VALIDATING|VALIDATED|PUBLISHING) sleep 15 ;;
    *) echo "Unknown Central status: $state" >&2; exit 1 ;;
  esac
done
echo "Central publication still pending. Check deployment $id in the Portal before retrying." >&2
exit 1
