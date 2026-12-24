#!/usr/bin/env bash
# Builds the Maven Central bundle for cx.snag:snag-android: signed (.asc), with md5/sha1 checksums, zipped in the
# layout the Central Portal accepts. Upload the zip at https://central.sonatype.com/publishing -> Publish Component.
#
# Needs: the cx.snag namespace verified in the Central Portal (DNS TXT on snag.cx), a GPG key whose public half is on
# keys.openpgp.org (gpg --keyserver keys.openpgp.org --send-keys <id>), and JAVA_HOME set to a JDK 17+.
set -euo pipefail
cd "$(dirname "$0")/.."
rm -rf build/central build/central-bundle.zip
./gradlew :snag:publishReleasePublicationToCentralRepository -PsignWithGpg
cd build/central
# Gradle already wrote the .md5/.sha1 checksums; Central doesn't want maven-metadata files.
find . -name 'maven-metadata*' -delete
ls cx/snag/snag-android/*/*.asc >/dev/null 2>&1 || { echo "No .asc signatures: is gpg set up?" >&2; exit 1; }
zip -qr ../central-bundle.zip cx
cd ..
echo "Bundle: $(pwd)/central-bundle.zip"
unzip -l central-bundle.zip | tail -n +4 | head -n -2
