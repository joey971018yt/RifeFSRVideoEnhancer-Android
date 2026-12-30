#!/usr/bin/env bash
# One-time migration to a persistent APK release signing key. Never run in CI.
set -euo pipefail
set +x
umask 077

repo=joey971018yt/RifeFSRVideoEnhancer-Android
if [[ $# -ne 2 || ( "$1" != --existing && "$1" != --new ) ]]; then
  echo "Usage: bash $0 --existing /safe/path/release.keystore OR --new /safe/path/release.p12" >&2
  exit 2
fi
mode=$1
keystore=$2
case "$keystore" in
  /*) ;;
  *) echo "Use an absolute path outside the repository." >&2; exit 2 ;;
esac

command -v gh >/dev/null || { echo "Install GitHub CLI and authenticate first: https://cli.github.com/" >&2; exit 2; }
gh auth status >/dev/null
[[ "$(gh api "repos/$repo" --jq '.permissions.admin')" == true ]] ||
  { echo "The authenticated GitHub account must administer $repo." >&2; exit 2; }

names=(ANDROID_KEYSTORE_BASE64 ANDROID_KEYSTORE_PASSWORD ANDROID_KEY_ALIAS ANDROID_KEY_PASSWORD)
existing=$(gh secret list -R "$repo" --json name --jq '.[].name')
for name in "${names[@]}"; do
  if grep -Fxq "$name" <<< "$existing"; then
    echo "Refusing to overwrite existing secret $name. Confirm the existing signing setup first." >&2
    exit 1
  fi
done

read -r -p "Release key alias: " alias
[[ -n "$alias" ]] || { echo "Alias cannot be empty." >&2; exit 2; }
read -r -s -p "Keystore password (save a copy securely): " ANDROID_KEYSTORE_PASSWORD; echo
[[ ${#ANDROID_KEYSTORE_PASSWORD} -ge 6 ]] || { echo "Password must contain at least six characters." >&2; exit 2; }
export ANDROID_KEYSTORE_PASSWORD

if [[ "$mode" == --new ]]; then
  [[ ! -e "$keystore" && ! -L "$keystore" ]] ||
    { echo "Refusing to overwrite an existing keystore." >&2; exit 1; }
  [[ -d "$(dirname "$keystore")" ]] || { echo "Create the private destination directory first." >&2; exit 2; }
  repo_root=$(cd "$(dirname "$0")/.." && pwd -P)
  target_dir=$(cd "$(dirname "$keystore")" && pwd -P)
  case "$target_dir" in
    "$repo_root"|"$repo_root"/*) echo "Store the new keystore outside the repository." >&2; exit 2 ;;
  esac
  read -r -s -p "Confirm password: " confirmed; echo
  [[ "$confirmed" == "$ANDROID_KEYSTORE_PASSWORD" ]] || { echo "Passwords do not match." >&2; exit 2; }
  read -r -p "Creating a new certificate can require existing users to reinstall once. Type NEW to proceed: " answer
  [[ "$answer" == NEW ]] || { echo "No changes made."; exit 1; }
  ANDROID_KEY_PASSWORD=$ANDROID_KEYSTORE_PASSWORD
  export ANDROID_KEY_PASSWORD
  if command -v java >/dev/null && java -version >/dev/null 2>&1 && command -v keytool >/dev/null; then
    keytool -genkeypair -storetype PKCS12 -keystore "$keystore" \
      -storepass:env ANDROID_KEYSTORE_PASSWORD -keypass:env ANDROID_KEY_PASSWORD \
      -alias "$alias" -keyalg RSA -keysize 3072 -validity 10000 \
      -dname "CN=RifeFSRVideoEnhancer"
  else
    command -v openssl >/dev/null || { echo "A JDK or OpenSSL is required." >&2; exit 2; }
    tmp=$(mktemp -d)
    trap 'rm -f "$tmp/key.pem" "$tmp/cert.pem"; rmdir "$tmp"' EXIT
    openssl req -new -newkey rsa:3072 -x509 -days 10000 \
      -keyout "$tmp/key.pem" -passout env:ANDROID_KEYSTORE_PASSWORD \
      -out "$tmp/cert.pem" -subj "/CN=RifeFSRVideoEnhancer"
    openssl pkcs12 -export -inkey "$tmp/key.pem" -in "$tmp/cert.pem" \
      -passin env:ANDROID_KEYSTORE_PASSWORD -passout env:ANDROID_KEYSTORE_PASSWORD \
      -name "$alias" -out "$keystore"
  fi
  chmod 600 "$keystore"
else
  [[ -f "$keystore" ]] || { echo "Keystore not found." >&2; exit 1; }
  command -v keytool >/dev/null && command -v java >/dev/null && java -version >/dev/null 2>&1 ||
    { echo "A JDK is required to verify an existing release keystore." >&2; exit 2; }
  read -r -s -p "Key password: " ANDROID_KEY_PASSWORD; echo
  [[ -n "$ANDROID_KEY_PASSWORD" ]] || { echo "Key password cannot be empty." >&2; exit 2; }
  export ANDROID_KEY_PASSWORD
  keytool -certreq -keystore "$keystore" -alias "$alias" \
    -storepass:env ANDROID_KEYSTORE_PASSWORD -keypass:env ANDROID_KEY_PASSWORD >/dev/null
fi

# Fail before updating the first secret if the encoded keystore exceeds GitHub's 48 KB secret limit.
encoded_size=$(base64 < "$keystore" | tr -d '\r\n' | wc -c | tr -d ' ')
[[ "$encoded_size" -le 49152 ]] || { echo "Encoded keystore exceeds GitHub's secret size limit." >&2; exit 1; }

# Pipe values over stdin rather than passing secrets in command arguments.
base64 < "$keystore" | tr -d '\r\n' | gh secret set ANDROID_KEYSTORE_BASE64 -R "$repo"
printf '%s' "$ANDROID_KEYSTORE_PASSWORD" | gh secret set ANDROID_KEYSTORE_PASSWORD -R "$repo"
printf '%s' "$alias" | gh secret set ANDROID_KEY_ALIAS -R "$repo"
printf '%s' "$ANDROID_KEY_PASSWORD" | gh secret set ANDROID_KEY_PASSWORD -R "$repo"
unset ANDROID_KEYSTORE_PASSWORD ANDROID_KEY_PASSWORD
echo "Configured repository signing secrets. Keep the keystore and passwords backed up privately."
gh secret list -R "$repo" --json name --jq '.[].name' | grep '^ANDROID_KEY'
