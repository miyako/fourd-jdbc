#!/bin/bash
# Signs every libfourd_jdbc.dylib below a directory with the Developer ID certificate and
# has Apple notarize them.
#
#   scripts/sign-macos.sh DIRECTORY
#
# The certificate lives in a keychain of its own that is gone afterwards. A
# bare library cannot be stapled; macOS looks the notarization up by hash.
set -euo pipefail
directory=$1
: "${APPLE_DEVELOPER_ID_CERTIFICATE:?}" "${APPLE_DEVELOPER_ID_CERTIFICATE_PASSWORD:?}" "${KEYCHAIN_PASSWORD:?}"
: "${NOTARYTOOL_APPLE_ID:?}" "${NOTARYTOOL_TEAM_ID:?}" "${NOTARYTOOL_PASSWORD:?}"

umask 077
work=$(mktemp -d "${RUNNER_TEMP:-/tmp}/fourd-jdbc-signing.XXXXXX")
keychain=$work/signing.keychain-db
trap 'security delete-keychain "$keychain" 2>/dev/null || true; rm -rf "$work"' EXIT

printf '%s' "$APPLE_DEVELOPER_ID_CERTIFICATE" | base64 --decode >"$work/certificate.p12"
security create-keychain -p "$KEYCHAIN_PASSWORD" "$keychain"
security set-keychain-settings -lut 3600 "$keychain"
security unlock-keychain -p "$KEYCHAIN_PASSWORD" "$keychain"
security import "$work/certificate.p12" -P "$APPLE_DEVELOPER_ID_CERTIFICATE_PASSWORD" \
	-t cert -f pkcs12 -k "$keychain" -T /usr/bin/codesign
rm "$work/certificate.p12"
security set-key-partition-list -S apple-tool:,apple:,codesign: -s -k "$KEYCHAIN_PASSWORD" "$keychain" >/dev/null
# codesign follows the chain through the search list; this machine is discarded.
security list-keychains -d user -s "$keychain" "$HOME/Library/Keychains/login.keychain-db"

identity=$(security find-identity -v -p codesigning "$keychain" \
	| sed -n 's/^ *[0-9]*) \([0-9A-F]\{40\}\) "Developer ID Application:.*/\1/p' | head -1)
test -n "$identity"

count=0
while IFS= read -r library; do
	codesign --force --timestamp --options runtime --identifier io.github.miyako.fourd-jdbc \
		--keychain "$keychain" --sign "$identity" "$library"
	codesign --verify --strict --verbose=2 "$library"
	count=$((count + 1))
done < <(find "$directory" -name libfourd_jdbc.dylib -type f)
test "$count" -gt 0

ditto -c -k "$directory" "$work/notarize.zip"
xcrun notarytool submit "$work/notarize.zip" --apple-id "$NOTARYTOOL_APPLE_ID" --team-id "$NOTARYTOOL_TEAM_ID" \
	--password "$NOTARYTOOL_PASSWORD" --wait --timeout 30m --output-format json | tee "$work/result.json"
# notarytool succeeds when the submission was processed, accepted or not.
python3 - "$work/result.json" <<'EOF'
import json, sys
sys.exit(0 if json.load(open(sys.argv[1]))["status"] == "Accepted" else "not notarized")
EOF
echo "$count libraries signed and notarized"
