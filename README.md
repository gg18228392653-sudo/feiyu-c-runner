# 肥鱼C

Android 上的 C 语言学习与运行工具。内置 TinyCC，支持离线编辑、自动缩进与括号配对、本地编译运行、常驻 stdin 输入栏、DeepSeek 兼容接口对话，以及通过 GitHub Releases 检查和应用内更新。AI 对话会根据完整内容总结并动态生成标题；历史记录支持右键重命名、置顶，旁聊分支带数字路径并可单独在新窗口中打开。

当前版本：`1.9.3`（`versionCode 15`）。最低 Android 8.0（API 26），目标 Android 14（API 34），APK 为 `arm64-v8a` debug 签名包。

## 下载与安装

公开仓库：<https://github.com/gg18228392653-sudo/feiyu-c-runner>

Android 安装包在仓库的 Releases 中发布，资产名为 `feiyu-c.apk`。首次从旧版升级到带远程更新的 `1.9.2` 时安装一次；之后应用会检查同一仓库的更新。

## 应用内更新

- 应用启动时检查 GitHub 最新正式 Release；也支持在“设置 → 更新”手动检查或关闭自动检查。
- Android JobScheduler 每 24 小时检查一次，发现 `versionCode` 更高的版本时发送通知。
- 用户确认“下载并安装”后，APK 下载到应用专属缓存，校验发布 SHA-256、包名、版本号和签名证书。
- 校验通过后通过只读的 `UpdateFileProvider` 交给 Android 系统安装器。首次使用需允许“安装未知应用”，最终安装仍需在系统界面确认。应用不会静默安装。
- 升级使用同签名覆盖安装，应用私有草稿、本地 C 文件、AI 对话和设置保留。

更新源配置在 `AppUpdater.java`，指向本仓库的 `/releases/latest`。只有正式 Release 生效，草稿和预发布不会推送。发布标签格式为 `v<versionName>-code<versionCode>`，例如 `v1.9.2-code14`。Release 必须包含：

| 资产 | 用途 |
| --- | --- |
| `feiyu-c.apk` | 可直接覆盖安装的 APK |
| `sha256.txt` | `<sha256>  feiyu-c.apk` 格式的校验文件 |

## 源码构建

需要 JDK 17、Android SDK Platform 34、Build-Tools 34.0.0。源码内含 arm64 原生库 `libtcc.so`、`libpty.so`。

```powershell
$env:JAVA_HOME = 'C:\path\to\jdk-17'
$env:ANDROID_HOME = 'C:\path\to\android-sdk'
.\gradlew.bat assembleDebug
```

输出：`app\build\outputs\apk\debug\app-debug.apk`。Windows 上 Gradle/AGP 对非 ASCII 项目路径可能报错，建议克隆到纯英文路径。

## 发布新版本

1. 同时递增 `app/build.gradle` 的 `versionCode` 和 `versionName`，保留现有更新签名证书。
2. 提交并推送 `main`，确保工作区干净且本机有匹配的 Android debug 签名密钥。
3. 使用有 Contents 写权限的 GitHub 令牌执行：

```powershell
$env:GITHUB_TOKEN = '<token>'
pwsh -File tools\publish-release.ps1 -Repository gg18228392653-sudo/feiyu-c-runner
```

脚本会重新构建、验签、创建 `v<version>-code<code>` Release、上传 APK 和 `sha256.txt`，最后公开 Release。脚本不包含任何令牌或签名私钥。
本机已有 Gradle 8.10.2 时可加 `-GradleExe 'C:\path\to\gradle.bat'` 跳过 Wrapper 下载。

## 目录

- `app/src/main/java/com/dayu/crunner/`：应用源码；`AppUpdater.java`、`UpdateCheckJob.java`、`UpdateFileProvider.java` 负责远程更新。
- `app/src/main/assets/`：TinyCC 编译器资源与对话系统提示。
- `app/src/main/jniLibs/arm64-v8a/`：原生运行库。
- `tools/`：原生库构建辅助、运行验证及发布脚本。
