#!/bin/bash
# Builds two app files with the tools in ../.tools:
#   ClipShot.apk            the normal app
#   ClipShot-auto-copy.apk  the same, plus sending copied text by itself. That needs an accessibility service, and
#                           Google Play Protect blocks apps with one when they come from outside the Play Store.
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME=$PWD/../.tools/jdk
export PATH=$JAVA_HOME/bin:$PATH
bt=$PWD/../.tools/sdk/build-tools/34.0.0
jar=$PWD/../.tools/sdk/platforms/android-34/android.jar

# Keep signing.jks: Android only installs updates signed with the same key.
[ -f signing.jks ] || (umask 077; "$JAVA_HOME/bin/keytool" -genkeypair -keystore signing.jks -storepass clipshot \
  -alias clipshot -keyalg RSA -keysize 3072 -validity 10000 -dname CN=ClipShot 2>/dev/null)

build() { # app file, folders with sources and resources
  local apk=$1 out=out/${1%.apk} dir res=() src=()
  shift
  mkdir -p "$out/classes" "$out/gen"
  for dir in "$@"; do
    "$bt/aapt2" compile --dir "$dir/res" -o "$out/res${#res[@]}.zip"
    res+=("$out/res${#res[@]}.zip")
    src+=("$dir/src")
  done
  if [ $# -gt 1 ]; then cp AndroidManifest.xml "$out/"
  else sed '/<!-- auto-copy/,/<!-- end auto-copy/d' AndroidManifest.xml >"$out/AndroidManifest.xml"; fi
  "$bt/aapt2" link -I "$jar" --manifest "$out/AndroidManifest.xml" --java "$out/gen" -o "$out/base.apk" "${res[@]}"
  javac -Xlint:-options -source 11 -target 11 -classpath "$jar" -d "$out/classes" \
    $(find "${src[@]}" "$out/gen" -name '*.java')
  "$bt/d8" --release --min-api 26 --lib "$jar" --output "$out" $(find "$out/classes" -name '*.class')
  (cd "$out" && /usr/bin/python3 -c "import zipfile; zipfile.ZipFile('base.apk','a',zipfile.ZIP_DEFLATED).write('classes.dex')")
  "$bt/zipalign" -f 4 "$out/base.apk" "$out/aligned.apk"
  "$bt/apksigner" sign --ks signing.jks --ks-pass pass:clipshot --v4-signing-enabled false --out "../$apk" "$out/aligned.apk"
  "$bt/apksigner" verify "../$apk"
}

rm -rf out
build ClipShot.apk . & first=$!
build ClipShot-auto-copy.apk . autocopy & second=$!
wait $first
wait $second
ls -l ../ClipShot*.apk
