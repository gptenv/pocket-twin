#!/usr/bin/env bash
# Run on the release owner's computer. Only encrypted GitHub Actions secrets leave it.
set -euo pipefail
repo=gptenv/pocket-twin
gh repo view "$repo" --json nameWithOwner --jq '.nameWithOwner'
dir="${XDG_CONFIG_HOME:-$HOME/.config}/pocket-twin/signing"
key="$dir/pockettwin.p12"
pass="$dir/key-password"
umask 077
mkdir -p "$dir"
if [[ ! -e "$key" && ! -e "$pass" ]]; then
    existing=$(gh secret list --repo "$repo" --json name --jq '.[].name')
    if grep -Eq '^POCKET_(KEYSTORE_B64|KEY_PASSWORD)$' <<< "$existing"; then
        echo 'Signing is already configured. Restore the original private key before making changes.' >&2
        exit 1
    fi
    openssl rand -hex 32 > "$pass"
    keytool -genkeypair -noprompt -storetype PKCS12 -keystore "$key" \
        -storepass:file "$pass" -alias pockettwin -keyalg RSA -keysize 3072 \
        -validity 10000 -dname 'CN=Pocket Twin Android Release'
fi
[[ -s "$key" && -s "$pass" ]] || { echo 'Incomplete signing backup.' >&2; exit 1; }
keytool -list -keystore "$key" -storepass:file "$pass" -alias pockettwin
base64 < "$key" | tr -d '\n' | gh secret set POCKET_KEYSTORE_B64 --repo "$repo"
tr -d '\n' < "$pass" | gh secret set POCKET_KEY_PASSWORD --repo "$repo"
echo "Keep an encrypted backup of $dir to sign future updates."
