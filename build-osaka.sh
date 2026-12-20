#!/usr/bin/env bash
# Yousj 播放器手动构建（无 Gradle）：aapt2 + javac + d8 + zipalign + apksigner
# 在大阪跑：固定签名 /root/signing/yousj-release.jks，密码只在大阪本机读取不打印
set -euo pipefail
cd "$(dirname "$0")"
source /opt/yousj-build/env.sh
BT="$ANDROID_HOME/build-tools/36.0.0"
AJ="$ANDROID_HOME/platforms/android-36/android.jar"
rm -rf out && mkdir -p out/gen out/classes out/dex
"$BT/aapt2" compile --dir res -o out/res.zip
"$BT/aapt2" link -o out/app-unsigned.apk -I "$AJ" \
  --manifest AndroidManifest.xml --java out/gen -A assets out/res.zip
find src out/gen -name '*.java' > out/sources.txt
javac -encoding UTF-8 -source 17 -target 17 -cp "$AJ" -d out/classes @out/sources.txt
"$BT/d8" --lib "$AJ" --output out/dex $(find out/classes -name '*.class')
cp out/app-unsigned.apk out/app-with-dex.apk
(cd out/dex && zip -q ../app-with-dex.apk classes.dex)
# 三维声解码器（arm64 静态可执行文件，运行时 exec）：stored 不压缩保证可提取执行
zip -q -0 out/app-with-dex.apk lib/arm64-v8a/libav3adec.so
"$BT/zipalign" -f -p 4 out/app-with-dex.apk out/app-aligned.apk
PW="$(sudo -n cat /root/signing/pass.txt | tr -d '\r\n')"
sudo -n env QEMU_LD_PREFIX="$QEMU_LD_PREFIX" JAVA_HOME="$JAVA_HOME" PATH="$PATH" \
  "$BT/apksigner" sign --ks /root/signing/yousj-release.jks --ks-key-alias yousj \
  --ks-pass "pass:$PW" --key-pass "pass:$PW" \
  --out YousjNCM-v1.6.0.apk out/app-aligned.apk
unset PW
sudo -n chown "$(id -un)" YousjNCM-v1.6.0.apk
"$BT/apksigner" verify --print-certs YousjNCM-v1.6.0.apk | grep -i 'SHA-256'
"$BT/aapt2" dump badging YousjNCM-v1.6.0.apk | head -2
ls -l YousjNCM-v1.6.0.apk
sha256sum YousjNCM-v1.6.0.apk
