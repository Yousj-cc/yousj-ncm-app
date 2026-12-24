# Yousj 音乐转换器（YousjNCM）

手机上的网易云 NCM 解密转换 + AI 人声分轨 + 音乐播放器三合一 Android App，夜城配色，和电脑版音频工坊同款图标与风格。

## 功能

- **NCM 解密转换**：打开自动扫描 `Download/netease/cloudmusic/Music/` 里的 .ncm（授权一次记住），也可打开系统文件管理器（小米澎湃/华为等）手动多选。本地解密保留歌名/歌手/专辑/封面，MP3 写回 ID3 标签。输出格式跟电脑版一样齐全：原格式 / WAV / M4A / MP3 / FLAC / MP4 / OGG / OPUS / WEBM。
- **音质增强**：转换页开关（默认关），开了走云端 Yousj Enhance v2 多给一份 `--enhanced` 版，原版保留。
- **AI 人声分轨**：云端 Kim Mel-Band RoFormer 人声 + HTDemucs 鼓/贝斯，输出原曲 / 人声 / 鼓点 / 贝斯 / 伴奏乐器 / 纯伴奏，格式 FLAC / WAV / MP3 / M4A / MP4 / OGG / OPUS / WEBM。NCM 先解密再分轨。结果手动逐条保存到可选输出目录。
- **音乐播放器**：圆形唱片封面、旋转、歌名歌手层级、进度拖动、单曲/列表循环、后台播放。标准 MediaSession + MediaStyle 通知，状态同步小米超级岛/系统媒体中心。播放列表持久化（关掉 App 再打开保持上次的歌、进度和循环模式），每首可从列表去掉（不删文件）；**.ncm 可直接播放**（本地解密到缓存，歌名/歌手/封面读 NCM 元信息），扫描目录里的 NCM 点「播放」直接进列表。
- **检查更新**：标题旁按钮，查版本接口，有新版下载覆盖安装。

分轨/增强/新格式转换走云端后端（yousj.cc 音频工坊，源码见 yousj666/yousj-audio-tools），处理完云端自动删除。仅处理你自己拥有的文件。

## 构建

无 Gradle，手动构建（Android SDK build-tools + android.jar）：

```bash
aapt2 compile --dir res -o res.zip
aapt2 link -o unsigned.apk -I android.jar --manifest AndroidManifest.xml -R res.zip --java gen --auto-add-overlay
javac -encoding UTF-8 -source 17 -target 17 -cp android.jar -d classes $(find src gen -name "*.java")
d8 --min-api 26 --lib android.jar --output . classes/cc/yousj/ncm/*.class
zip unsigned.apk classes.dex
zipalign -f 4 unsigned.apk aligned.apk
apksigner sign --ks <your-keystore> --out YousjNCM.apk aligned.apk
```

签名说明：官方包用 Yousj 固定签名（私钥不公开、不在本仓库）。自己构建请用自己的 keystore 签名，包名 `cc.yousj.ncmconverter`，versionCode 只升不降才能覆盖升级。

## 许可

MIT。闽ICP备2024081644号-2 · yousj@yousj.cc

## License

MIT + NO CLAUDE License (MITNC-1.0) — see [LICENSE](LICENSE). No Claude / Anthropic use permitted.
