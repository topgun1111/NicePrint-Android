#!/usr/bin/env bash
set -euo pipefail
umask 077
bundle="$RUNNER_TEMP/niceprint-signing.json"
store="$RUNNER_TEMP/niceprint-signing.p12"
sdk_tools="$ANDROID_HOME/build-tools/35.0.0"

if [ "$1" = prepare ]; then
  trap 'rm -f "$store"' EXIT
  if [ -n "${NICEPRINT_SIGNING_BUNDLE:-}" ]; then
    printf '%s' "$NICEPRINT_SIGNING_BUNDLE" > "$bundle"
    exit 0
  fi
  if [ "${NICEPRINT_PROVISION_SIGNING:-}" != true ] || [ -z "${NICEPRINT_PROVISION_TOKEN:-}" ]; then
    printf '%s\n' '::error::Set the one-time NICEPRINT_PROVISION_TOKEN and request permanent key provisioning.'
    exit 1
  fi

  # The first key is generated and stored inside GitHub Actions. No key material is published.
  export NICEPRINT_KEY_PASSWORD
  NICEPRINT_KEY_PASSWORD="$(openssl rand -base64 36)"
  printf '::add-mask::%s\n' "$NICEPRINT_KEY_PASSWORD"
  keytool -genkeypair -storetype PKCS12 -keystore "$store" -alias niceprint \
    -storepass:env NICEPRINT_KEY_PASSWORD -keyalg RSA -keysize 3072 -validity 18250 \
    -dname 'CN=NicePrint Android' >/dev/null 2>&1
  certificate="$(keytool -exportcert -storetype PKCS12 -keystore "$store" -alias niceprint \
    -storepass:env NICEPRINT_KEY_PASSWORD | sha256sum | awk '{print $1}')"
  python3 - "$store" "$certificate" > "$bundle" <<'PY'
import base64, json, os, pathlib, sys
print(json.dumps({
    "keystore": base64.b64encode(pathlib.Path(sys.argv[1]).read_bytes()).decode(),
    "password": os.environ["NICEPRINT_KEY_PASSWORD"],
    "certificate": sys.argv[2],
}, separators=(",", ":")))
PY
  GH_TOKEN="$NICEPRINT_PROVISION_TOKEN" gh secret set NICEPRINT_SIGNING_BUNDLE --repo "$GITHUB_REPOSITORY" < "$bundle"
  GH_TOKEN="$NICEPRINT_PROVISION_TOKEN" gh secret delete NICEPRINT_PROVISION_TOKEN --repo "$GITHUB_REPOSITORY" || {
    printf '%s\n' '::warning::The signing bundle was saved. Remove the one-time provisioning secret from repository settings.'
  }
  exit 0
fi

test "$1" = sign
trap 'rm -f "$bundle" "$store" "$RUNNER_TEMP/niceprint-password" "$RUNNER_TEMP/previous-niceprint.apk" "$RUNNER_TEMP/aligned.apk"' EXIT
python3 - "$bundle" "$store" "$RUNNER_TEMP/niceprint-password" <<'PY'
import base64, json, pathlib, sys
bundle = json.loads(pathlib.Path(sys.argv[1]).read_text())
pathlib.Path(sys.argv[2]).write_bytes(base64.b64decode(bundle["keystore"], validate=True))
pathlib.Path(sys.argv[3]).write_text(bundle["password"] + "\n")
PY
expected="$(jq -er '.certificate | select(test("^[0-9a-f]{64}$"))' "$bundle")"
previous="$(gh api "repos/$GITHUB_REPOSITORY/releases" --paginate \
  --jq '.[] | select(.draft == false and .prerelease == false) | .tag_name' | sed -n '1p')"
certificate() {
  "$sdk_tools/apksigner" verify --print-certs "$1" | awk '/Signer #1 certificate SHA-256 digest:/ {print tolower($NF)}'
}
if [ -n "$previous" ]; then
  gh release download "$previous" --repo "$GITHUB_REPOSITORY" --pattern NicePrint-Android.apk \
    --output "$RUNNER_TEMP/previous-niceprint.apk"
  test "$(certificate "$RUNNER_TEMP/previous-niceprint.apk")" = "$expected" || {
    printf '%s\n' '::error::The permanent signer differs from the previous release.'
    exit 1
  }
fi
mkdir -p release
"$sdk_tools/zipalign" -f 4 app/build/outputs/apk/release/app-release-unsigned.apk "$RUNNER_TEMP/aligned.apk"
"$sdk_tools/apksigner" sign --ks "$store" --ks-key-alias niceprint \
  --ks-pass "file:$RUNNER_TEMP/niceprint-password" --out release/NicePrint-Android.apk "$RUNNER_TEMP/aligned.apk"
test "$(certificate release/NicePrint-Android.apk)" = "$expected"
(cd release && sha256sum NicePrint-Android.apk > SHA256SUMS.txt)
