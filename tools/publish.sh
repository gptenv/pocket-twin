#!/usr/bin/env bash
# Publish a fresh checkout or an extracted source distribution to its intended new repo.
set -euo pipefail
cd "$(dirname "$0")/.."
repo=gptenv/pocket-twin
url="https://github.com/$repo.git"
case "${1:-}" in
    --sign) command -v keytool >/dev/null; command -v openssl >/dev/null ;;
    '') ;;
    *) echo "Usage: bash tools/publish.sh [--sign]" >&2; exit 2 ;;
esac
gh auth status --hostname github.com
if [[ ! -d .git ]]; then
    git init -b main
    if [[ -f pocket-twin.bundle ]]; then
        git fetch ./pocket-twin.bundle main
        git update-ref refs/heads/main FETCH_HEAD
        git reset --mixed HEAD
    else
        git add -- LICENSE README.md .gitignore .github/workflows/android.yml app/src/main tools
        git -c user.name='Pocket Twin contributors' -c user.email='noreply@users.noreply.github.com' \
            commit -m 'Build Pocket Twin profiles and Android-x86 console'
    fi
fi
[[ $(git branch --show-current) == main ]] || { echo 'Select main first.' >&2; exit 1; }
git diff --exit-code HEAD -- >/dev/null || { echo 'Review uncommitted changes first.' >&2; exit 1; }
origin=$(git remote get-url origin 2>/dev/null || true)
if [[ -z "$origin" ]]; then
    gh repo create "$repo" --public --description "Android work profiles and a local QEMU console for Termux"
    git remote add origin "$url"
elif [[ "$origin" != "$url" ]]; then
    echo 'Unexpected remote. Nothing was pushed.' >&2
    exit 1
fi
if [[ ${1:-} == --sign ]]; then
    bash tools/configure-signing.sh
fi
git -c 'credential.https://github.com.helper=' \
    -c 'credential.https://github.com.helper=!gh auth git-credential' push -u origin main
echo "https://github.com/$repo/actions"
