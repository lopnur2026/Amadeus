# Amadeus（腾讯云语音识别改造版）

这是对 GitHub 开源项目 [Yink/Amadeus](https://github.com/Yink/Amadeus) 的个人改造版，目标是在**不依赖 Google App / Google Play 服务**的前提下，让《命运石之门》里的 Amadeus（牧瀬红莉栖）能用**普通话**和**日语原版**语音触发台词。

本仓库 fork 自 `Yink/Amadeus`，原项目许可证为 GPLv3，本改造版继续沿用 GPLv3。

## 改了什么

- 去掉原版对 `SpeechRecognizer` 和 Google App（`com.google.android.googlequicksearchbox`）的依赖；
- 改为「手机本地录音 + 腾讯云一句话识别（SentenceRecognition）」：
  - 录音：`AudioRecord`，16kHz / 16bit / 单声道 PCM；
  - 自动静音检测：说完约 0.9 秒自动结束，最长录 10 秒，6 秒没检测到说话就放弃；
  - 云端识别语言：普通话（`16k_zh`）、日语（`16k_ja`）、英语（`16k_en`）；
  - 签名：腾讯云 TC3-HMAC-SHA256，用 Android 自带 `HttpURLConnection` 直连，不引入额外网络库；
- 点击红莉栖开始录音识别，识别文字仍走原来的台词匹配逻辑，台词、表情动画、字幕保持原样；
- 中文和日语触发词都做了本地化，并支持用 `|` 写多个同义别名（例如「克里斯蒂娜|克莉斯缇娜|クリスティーナ」）；
- 日语界面和日语字幕补全为日文（原版 `values-ja` 里是英文）；
- 修复现代 Android 兼容问题：AndroidX 迁移、Android 13 通知权限、Android 12+ 精确闹钟回退、Android 8+ 通知渠道、Android 12+ `PendingIntent` 不可变标志；
- Gradle 从 2017 年的 AGP 3.0.1 / Gradle 4.1 升级到 AGP 7.4.2 / Gradle 7.5.1，`compileSdk 33`、`minSdk 23`。

## 运行条件

1. 一台 **Android 6.0（API 23）及以上** 的安卓手机；
2. 手机能联网（语音识别需要访问 `asr.tencentcloudapi.com`）；
3. **腾讯云账号**，并开通「语音识别」服务；
4. 在腾讯云控制台创建一对 **SecretId / SecretKey**。

不需要安装 Google 应用，不需要 Google 服务框架（GMS）。

> 腾讯云语音识别是否收费、有没有免费额度，以腾讯云控制台当前展示为准。

## 腾讯云配置步骤

1. 登录腾讯云控制台，开通「语音识别（ASR）」服务；
2. 打开「访问管理 CAM → 用户 → 新建用户」，建议创建一个**子账号**，只授予语音识别相关权限（至少能调用 `SentenceRecognition` 接口）；
3. 为该子账号创建 API 密钥，拿到 `SecretId` 和 `SecretKey`；
4. 在手机上安装 APK，打开应用，点左下角/左上角的 `Amadeus` 图标进入设置；
5. 在「腾讯云语音识别」里填入 `SecretId` 和 `SecretKey`；
6. 在同一设置页选择「语音识别语言」：普通话（简体中文）/ 日本語（日语原版）/ English；
7. 返回启动页，点「连接到助手」，进入主界面后**单击**红莉栖开始说话；识别结果会匹配台词并播放 / 显示字幕。

## 使用说明

- **单击红莉栖**：开始录音，显示「正在聆听…」；说完停顿后自动上传识别，显示「正在识别…」；
- **长按红莉栖**：循环随机播放台词，再长按一次停止；
- 红莉栖正在说话或循环播放时，单击不会启动录音，避免麦克风把她的声音录进去；
- 首次使用会申请麦克风权限（`RECORD_AUDIO`）；
- 如果没填 SecretId/SecretKey，点红莉栖会提示先去设置里填写；
- 界面语言和识别语言是两个独立设置：界面语言决定菜单/字幕语言，识别语言决定用哪个腾讯云模型、匹配哪套关键词。

### 能识别的普通话关键词（部分）

- 你好 / 早上好 / 下午好 / 晚上好
- 克里斯蒂娜 / 克莉斯缇娜 / 克里斯汀娜
- 时间机器 / 时光机 / 时间旅行 / 欧洲核子 / 反物质
- 栗子饭 / 龟派气功 / 真帆 / 萨列里 / 比屋定
- 阿玛迪斯 / 助手 / 记忆 / 科学 / 好身材 / 性感 / 欧派
- 僵尸 / 丧尸

### 日语原版关键词（部分）

- クリスティーナ / クリスティナ
- ぬるぽ / ヌルポ
- タイムマシン / タイムトラベル / セルン
- 栗ご飯 / かめはめ波 / 真帆 / サリエリ / 比屋定
- アマデウス / 助手 / メモリー / サイエンス
- おはよう / こんにちは / こんばんは
- おっぱい / セクシー / ナイスボディ 等

完整关键词见：

- 中文：`app/src/main/res/values-zh-rCN/strings.xml`
- 日语：`app/src/main/res/values-ja/strings.xml`
- 英语：`app/src/main/res/values/strings.xml`

## 源码结构（主要改动文件）

| 文件 | 作用 |
| --- | --- |
| `app/src/main/java/com/example/yink/amadeus/TencentAsrClient.java` | 新增：本地录音 + 静音检测 + 腾讯云一句话识别 + TC3 签名 |
| `app/src/main/java/com/example/yink/amadeus/MainActivity.java` | 点击红莉栖改为调用腾讯云识别，按识别语言匹配对应语言资源 |
| `app/src/main/java/com/example/yink/amadeus/LaunchActivity.java` | 删除 Google App 检测；加 Android 13 通知权限和通知渠道 |
| `app/src/main/java/com/example/yink/amadeus/Amadeus.java` | 关键词支持 `|` 多别名匹配，大小写处理用 `Locale.ROOT` |
| `app/src/main/java/com/example/yink/amadeus/LangContext.java` | 正确解析 `zh-rCN` / `zh-CN` / `ja` 等语言标签；默认界面语言改为简体中文 |
| `app/src/main/res/values-zh-rCN/strings.xml` | 中文字幕、设置项、中文触发词别名 |
| `app/src/main/res/values-ja/strings.xml` | 日语界面、日语字幕、日语触发词别名 |
| `app/src/main/res/values/arrays.xml` | 识别语言列表：普通话 / 日本語 / English |
| `app/src/main/res/xml/preferences.xml` | 新增腾讯云 SecretId / SecretKey 设置项 |
| `app/src/main/AndroidManifest.xml` | 加 INTERNET、POST_NOTIFICATIONS、SCHEDULE_EXACT_ALARM 权限；关闭备份保护密钥 |
| `build.gradle`、`app/build.gradle`、`gradle.properties` | 升级 Gradle / AGP / AndroidX 依赖 |

## 构建方法

环境要求：

- JDK 11
- Android SDK Platform 33、Build-Tools 33.0.2
- Gradle 7.5.1（本地交付目录自带 `gradlew` / wrapper；在 GitHub 上获取源码时若缺少 `gradle-wrapper.jar`，先执行 `gradle wrapper --gradle-version 7.5.1` 生成即可）

在项目根目录创建 `local.properties`（此文件已被 `.gitignore` 忽略，不要提交）：

```properties
sdk.dir=你的 Android SDK 绝对路径
```

然后执行：

```bash
./gradlew assembleDebug
```

Windows 下用：

```powershell
.\gradlew.bat assembleDebug
```

生成的 APK 位于：

```
app/build/outputs/apk/debug/app-debug.apk
```

> 当前构建环境没有连接 Android 真机/模拟器：已完成 Gradle 编译、APK 打包、`apksigner` 签名校验、`aapt2` 清单/权限/资源校验；**尚未做真机麦克风与腾讯云真实密钥联调**。实际语音识别效果需你在手机上填入自己的腾讯云密钥后验证。

## 安全说明

- SecretId / SecretKey 只保存在应用自己的 SharedPreferences 里，源码中没有写死任何密钥；
- 已把 `android:allowBackup` 改为 `false`，减少备份把密钥带走的可能；
- 仍建议使用**只授予语音识别权限的子账号**密钥；不要把填好密钥的手机或 APK 分享给别人；
- 如果密钥泄露，立即到腾讯云控制台禁用或删除该密钥。

## 已知限制

- 必须联网；没有集成离线语音识别（如 Vosk / Whisper），断网时点红莉栖会提示识别出错；
- 腾讯云一句话识别单次限制 60 秒 / 3MB，本改造版自己限制最长录音 10 秒，正常短句够用；
- 语音触发依赖腾讯云识别文本和关键词匹配，同音字/口音可能识别成别的词；可自行在 `strings.xml` 里加 `|` 别名；
- 应用界面里输出语音仍是原版日语语音资源（角色配音），中文/日语只影响识别输入和字幕语言；
- 闹钟功能沿用原版逻辑，Android 12+ 没有精确闹钟权限时会自动退化为非精确闹钟。

## 原项目与致谢

- 原项目：[Yink/Amadeus](https://github.com/Yink/Amadeus)
- 原项目作者：Yink
- 原版是《命运石之门 0》中 Amadeus 应用的 Android 复刻，主要作者自用为 cosplay 道具，界面还原优先。
- 许可证：GNU General Public License v3（见 `LICENSE`）。