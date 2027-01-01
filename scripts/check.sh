#!/usr/bin/env bash
# Default is compile only. Only --plus-phone signs a phone build from main sources.
set -euo pipefail
cd "$(dirname "$0")/.."
mode=${1:-main}
plus=
phone=
if [[ "$mode" = --plus-phone ]]; then
    phone=1
    mode=--plus
    : "${PLUS_KEYSTORE:?Set PLUS_KEYSTORE to the private signing store}"
    : "${PLUS_PASSWORD_FILE:?Set PLUS_PASSWORD_FILE to its password file}"
    [[ -s "$PLUS_KEYSTORE" && -s "$PLUS_PASSWORD_FILE" ]]
fi
if [[ "$mode" = --plus || "$mode" = --plus-lab ]]; then
    plus="$PWD"
    if [[ "$mode" = --plus-lab ]]; then mode=lab; else mode=main; fi
fi
[[ "$mode" = main || "$mode" = --lab || "$mode" = lab ]] || exit 2
[[ "$mode" != --lab ]] || mode=lab
if [[ $# -gt 0 ]]; then shift; fi
frames=()
for frame in "$@"; do
    if [[ "$frame" = /* ]]; then frames+=("$frame"); else frames+=("$PWD/$frame"); fi
done
repo="$PWD"
root="$repo/assistant"
build="$PWD/.build/android-companion"
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
tools="$sdk/build-tools/35.0.0"
android="$sdk/platforms/android-35/android.jar"
if [[ -z "${JAVA_HOME:-}" && -d /opt/homebrew/opt/openjdk@21 ]]; then
    export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
fi
export PATH="${JAVA_HOME:?Set JAVA_HOME to JDK 21}/bin:$tools:$PATH"
umask 077
mkdir -p "$build/deps" "$build/$mode"
zxing="$build/deps/core-3.5.3.jar"
if [[ ! -f "$zxing" ]]; then
    curl -fLsS https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.3/core-3.5.3.jar -o "$zxing.tmp"
    mv "$zxing.tmp" "$zxing"
fi
echo "8d8064c1636fdaef7189dd9055c7d59950a8940a12f2293956446ec3c109fd82  $zxing" | shasum -a 256 -c -
cd "$build/$mode"
work=$(mktemp -d "$PWD/check.XXXXXX")
# Finished APKs live outside this per-run workspace. Failed checks also leave
# large resource archives, so remove just the directory created above.
trap 'rm -rf -- "$work"' EXIT
mkdir -p "$work"/{classes,tests,java,dex}
cp -R "$root/src/main/res" "$work/res"
cp "$root/src/standalone/AndroidManifest.xml" "$work/"
if [[ "$mode" = lab ]]; then
    if [[ ! -s site.key ]] || ! openssl x509 -in site.crt -noout -checkend 3600 >/dev/null 2>&1 ||
       ! grep -q '^authorityKeyIdentifier=' localhost.cnf; then
        openssl req -x509 -newkey rsa:2048 -nodes -days 3 -subj /CN=LegadoLab \
            -addext basicConstraints=critical,CA:TRUE -addext keyUsage=critical,keyCertSign,cRLSign \
            -addext subjectKeyIdentifier=hash -keyout ca.key -out ca.crt 2>/dev/null
        openssl req -newkey rsa:2048 -nodes -subj /CN=localhost -keyout site.key -out site.csr 2>/dev/null
        printf '%s\n' 'subjectAltName=DNS:localhost' 'basicConstraints=CA:FALSE' 'extendedKeyUsage=serverAuth' \
            'authorityKeyIdentifier=keyid:always' 'subjectKeyIdentifier=hash' > localhost.cnf
        openssl x509 -req -in site.csr -CA ca.crt -CAkey ca.key -CAcreateserial -days 2 \
            -extfile localhost.cnf -out site.crt
    fi
    mkdir -p "$work/res"/{raw,xml}
    cp ca.crt "$work/res/raw/lab.crt"
    cat > "$work/res/xml/local.xml" <<'XML'
<network-security-config>
    <base-config cleartextTrafficPermitted="false"/>
    <domain-config cleartextTrafficPermitted="true"><domain>127.0.0.1</domain></domain-config>
    <domain-config cleartextTrafficPermitted="true"><domain>localhost</domain><trust-anchors><certificates src="@raw/lab"/></trust-anchors></domain-config>
</network-security-config>
XML
    sed -e 's@<application @<application android:networkSecurityConfig="\@xml/local" @' \
        "$root/src/standalone/AndroidManifest.xml" > "$work/AndroidManifest.xml"
fi
# Match Gradle's main roots. Only the SDK lab build can replace production
# classes, and only when it has a file at the same package-relative path.
sources=()
add_module_sources() {
    local src="$1/src" dir file
    for dir in "$src/main/java" "$src/main/features/"* "$src/lab/java"; do
        [[ -d "$dir" ]] || continue
        if [[ "$dir" = "$src/lab/java" && "$mode" != lab ]]; then continue; fi
        while IFS= read -r file; do
            if [[ "$mode" = lab && "$dir" != "$src/lab/java" && -f "$src/lab/java/${file#"$dir"/}" ]]; then
                continue
            fi
            sources+=("$file")
        done < <(find "$dir" -type f -name '*.java' | LC_ALL=C sort)
    done
}
add_module_sources "$root"
resources=()
release=8
libraries=("$zxing")
classpath="$android:$zxing"
if [[ -n "$plus" ]]; then
    release=17
    aar="$build/deps/webkit-1.12.1.aar"
    if [[ ! -f "$aar" ]]; then
        curl -fLsS https://dl.google.com/dl/android/maven2/androidx/webkit/webkit/1.12.1/webkit-1.12.1.aar -o "$aar.tmp"
        mv "$aar.tmp" "$aar"
    fi
    echo "18a0a51ad129e0c8563f031d46c8a7e61169f56ae84e562a0d75686941262111  $aar" | shasum -a 256 -c -
    unzip -p "$aar" classes.jar > "$work/webkit.jar"
    libraries+=("$work/webkit.jar")
    classpath="$classpath:$work/webkit.jar"
    bash "$plus/parser/build.sh" "${PLUS_ABI:-arm64-v8a}"
    app="$plus/app/src/main"
    python3 "$repo/scripts/check_source_assets.py"
    python3 "$repo/scripts/check-manifest.py" "$work/AndroidManifest.xml" "$mode"
    aapt2 compile --dir "$app/res" -o "$work/plus.zip"
    resources=(-0 ttf -0 otf -A "$app/assets" --extra-packages org.legado.companion:org.legado.plus "$work/plus.zip")
    add_module_sources "$plus/app"
fi
aapt2 compile --dir "$work/res" -o "$work/res.zip"
aapt2 link -I "$android" --manifest "$work/AndroidManifest.xml" --java "$work/java" \
    -o "$work/base.zip" "$work/res.zip" ${resources[@]+"${resources[@]}"}
javac -encoding UTF-8 --release "$release" -cp "$classpath" -d "$work/classes" \
    "$work/java/org/legado/"*/R.java "${sources[@]}"
javac -encoding UTF-8 --release 8 -cp "$work/classes:$android:$zxing" -d "$work/tests" \
    "$root/src/test/java/org/legado/companion/"*.java
java -cp "$work/classes:$work/tests:$zxing" org.legado.companion.ScanDecoderTest ${frames[@]+"${frames[@]}"}
java -cp "$work/classes:$work/tests:$zxing" org.legado.companion.PairingTest
java -cp "$work/classes:$work/tests:$zxing" org.legado.companion.ReadingFrameTest
java -cp "$work/classes:$work/tests:$zxing" org.legado.companion.ShelfReferenceTest
if [[ -n "$plus" ]]; then
    tests="$plus/app/src/test/java/org/legado/plus"
    javac -encoding UTF-8 --release 17 -cp "$work/classes:$android" -d "$work/tests" "$tests/"*.java
    for test in DavEndpointTest CatalogLinkTest BoxAddressTest BoxNotesTest BoxShelfTest \
                ReadingClockTest GroupDataTest ChapterMatchTest WebSourceTest; do
        java -cp "$work/classes:$work/tests:$android" "org.legado.plus.$test"
    done
fi
jar cf "$work/app.jar" -C "$work/classes" .
d8 --min-api 26 --lib "$android" --output "$work/dex" "$work/app.jar" "${libraries[@]}"
if [[ "$mode" = lab || -n "$phone" ]]; then
    (cd "$work/dex" && zip -q "$work/base.zip" classes.dex)
    if [[ -n "$plus" ]]; then
        abi="${PLUS_ABI:-arm64-v8a}"
        mkdir -p "$work/lib/$abi"
        cp "$plus/.build/parser/jniLibs/$abi/"*.so "$work/lib/$abi/"
        (cd "$work" && zip -q "$work/base.zip" lib/"$abi"/*.so)
    fi
    zipalign -P 16 -f 4 "$work/base.zip" "$work/aligned.apk"
fi
if [[ -n "$phone" ]]; then
    python3 "$repo/scripts/check_source_assets.py" "$work/aligned.apk"
    output="$plus/.build/android-plus/phone"
    mkdir -p "$output"
    apksigner sign --ks "$PLUS_KEYSTORE" --ks-pass "file:$PLUS_PASSWORD_FILE" \
        --ks-key-alias "${PLUS_KEY_ALIAS:-legado-plus}" --out "$work/phone.apk" "$work/aligned.apk"
    apksigner verify --verbose --print-certs "$work/phone.apk"
    zipalign -c -P 16 4 "$work/phone.apk"
    aapt2 dump badging "$work/phone.apk" > "$work/badging.txt"
    python3 "$repo/scripts/phone-assets.py" "$work" "$output" "$abi"
elif [[ "$mode" = lab ]]; then
    if [[ ! -s lab.jks ]]; then
        keytool -genkeypair -keystore lab.jks -storepass android -alias test -keypass android \
            -keyalg RSA -dname CN=LegadoLab -validity 30
    fi
    output=$PWD
    if [[ -n "$plus" ]]; then output="$plus/.build/android-plus/lab"; mkdir -p "$output"; fi
    apksigner sign --ks lab.jks --ks-pass pass:android --out "$output/loopback.apk" "$work/aligned.apk"
    apksigner verify "$output/loopback.apk"
fi
