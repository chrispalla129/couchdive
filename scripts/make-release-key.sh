#!/bin/sh
# Creates the key that signs releases. With --github, also stores it as secrets of the GitHub repo.
# Back up the key folder: without this key, nobody can install an update over an existing install.
set -eu
umask 077
repo=chrispalla129/couchdive
keydir=${RELEASE_KEY_DIR:-"$HOME/.local/share/couchdive"}
if [ -e "$keydir/release.p12" ]; then
    echo "Using the existing key in $keydir"
else
    mkdir -p "$keydir"
    openssl rand -hex 32 > "$keydir/password"
    PASSWORD=$(cat "$keydir/password") keytool -genkeypair -storetype PKCS12 -keystore "$keydir/release.p12" \
        -storepass:env PASSWORD -alias couchdive -keyalg RSA -keysize 4096 -validity 10950 -dname CN=Couchdive
    echo "Created a key in $keydir. Back up that folder."
fi
if [ "${1:-}" = --github ]; then
    base64 < "$keydir/release.p12" | gh secret set RELEASE_KEY -R "$repo"
    gh secret set RELEASE_PASSWORD -R "$repo" < "$keydir/password"
fi
