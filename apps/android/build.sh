#!/bin/bash
# 不用 Gradle / Android Studio，直接用 build-tools 打 APK：
#   Go 交叉编译 p2pcp → lib/arm64-v8a/libp2pcp.so
#   图标：appicon.svg → 多密度 mipmap（rsvg-convert），与 res/ 合并 → aapt2 compile / link（生成 R.java）
#   javac（src + R.java）→ d8 → 塞进 dex 和 so → zipalign → apksigner
#
#   ./build.sh            构建 out/p2p-direct.apk
#   ./build.sh install    构建并 adb install
#
# 依赖：/opt/android-sdk/build-tools（pacman: android-sdk-build-tools）、JDK、Go、rsvg-convert（librsvg，可选）；
# android.jar 第一次运行时下载到 ~/.cache/uu-remote-study/android-35/。
# 会合服务器地址取 ~/.config/p2pcp/server（电脑端 install.sh 写的），写进 APK 的 assets。
# 不再写房间密钥：每台手机第一次打开时自己生成设备密钥，加好友靠邀请码（通讯录模式，lab/p2pcp/pair.go）。
set -euo pipefail
cd "$(dirname "$0")"
BT=${BT:-/opt/android-sdk/build-tools/37.0.0}
CACHE=~/.cache/uu-remote-study
JAR=$CACHE/android-35/android.jar
OUT=out
SERVER=${SERVER:-$(cat ~/.config/p2pcp/server 2>/dev/null || true)}  # 可以是同一台服务器的几个端口，p2pcp 每轮换一个
SVG=../assets/appicon.svg
PNG_FALLBACK=../../lab/p2pcp/appicon.png
MAIN_GO=../../lab/p2pcp/main.go

if [ ! -f "$JAR" ]; then
	mkdir -p "$CACHE"
	curl -sSfL -o "$CACHE/platform-35.zip" https://dl.google.com/android/repository/platform-35_r02.zip
	(cd "$CACHE" && unzip -q -o platform-35.zip)
fi
[ -n "$SERVER" ] || { echo "缺少会合服务器地址：SERVER=IP:7001 ./build.sh，或先运行 apps/pc/install.sh"; exit 1; }

# 版本号跟 Go 核心走：const version = "x.y.z"
VERSION=$(sed -n 's/^const version = "\([^"]*\)".*/\1/p' "$MAIN_GO" 2>/dev/null | head -n1 || true)
[ -n "$VERSION" ] || { echo "读不到 $MAIN_GO 里的 const version"; exit 1; }

rm -rf "$OUT" && mkdir -p "$OUT"/{res,resin,gen,classes,stage/lib/arm64-v8a,assets}

# 1. Go 核心：Android 上的 Go 静态可执行文件，伪装成 .so 才能被安装器解压到可执行目录
(cd ../../lab && GOOS=linux GOARCH=arm64 CGO_ENABLED=0 go build -trimpath -ldflags "-s -w" -o "$OLDPWD/$OUT/stage/lib/arm64-v8a/libp2pcp.so" ./p2pcp)

# 2. 资源：静态 res/ + 由 appicon.svg 派生的多密度位图图标（Android 8+ 走 mipmap-anydpi-v26 自适应图标）
cp -R res/. "$OUT/resin/"
for d in mdpi:48 hdpi:72 xhdpi:96 xxhdpi:144 xxxhdpi:192; do
	dir="$OUT/resin/mipmap-${d%%:*}"
	px=${d##*:}
	mkdir -p "$dir"
	if command -v rsvg-convert >/dev/null 2>&1; then
		rsvg-convert -w "$px" -h "$px" "$SVG" -o "$dir/ic_launcher.png"
	elif [ -f "$PNG_FALLBACK" ]; then
		cp "$PNG_FALLBACK" "$dir/ic_launcher.png"
	else
		echo "没有 rsvg-convert，也找不到 $PNG_FALLBACK"; exit 1
	fi
	cp "$dir/ic_launcher.png" "$dir/ic_launcher_round.png"
done
"$BT/aapt2" compile --dir "$OUT/resin" -o "$OUT/res/res.zip"
printf 'server=%s\n' "$SERVER" > "$OUT/assets/config.properties"
"$BT/aapt2" link -o "$OUT/base.apk" -I "$JAR" --manifest AndroidManifest.xml \
	--min-sdk-version 29 --target-sdk-version 34 --version-code "$(date +%s)" --version-name "$VERSION" \
	--java "$OUT/gen" -A "$OUT/assets" "$OUT/res/res.zip"

# 3. Java（含生成的 R.java）→ dex
javac --release 17 -nowarn -encoding UTF-8 -cp "$JAR" -d "$OUT/classes" $(find src "$OUT/gen" -name '*.java')
"$BT/d8" --lib "$JAR" --min-api 29 --output "$OUT/stage" $(find "$OUT/classes" -name '*.class')

# 4. 拼包、对齐、签名
python3 - "$OUT" <<'EOF'
import sys, zipfile, os
out = sys.argv[1]
with zipfile.ZipFile(f"{out}/base.apk", "a", zipfile.ZIP_DEFLATED) as z:
    z.write(f"{out}/stage/classes.dex", "classes.dex")
    z.write(f"{out}/stage/lib/arm64-v8a/libp2pcp.so", "lib/arm64-v8a/libp2pcp.so")
EOF
"$BT/zipalign" -f -p 4 "$OUT/base.apk" "$OUT/aligned.apk"
KS=$CACHE/debug.keystore
[ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -storepass android -keypass android -alias debug \
	-keyalg RSA -keysize 2048 -validity 10000 -dname "CN=uulab debug" >/dev/null 2>&1
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --out "$OUT/p2p-direct.apk" "$OUT/aligned.apk"
ls -la "$OUT/p2p-direct.apk"
echo "版本 $VERSION"

if [ "${1:-}" = install ]; then
	adb install -r "$OUT/p2p-direct.apk"
fi
