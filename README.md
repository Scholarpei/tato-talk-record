# 映迹 · Tato Talk Record

面向多个对话的个人视频目录。聚合墙按内容合并重复来源，在原对话中保留每条消息。播放进度按文件记录，已看、收藏和「不感兴趣」在确认相同的内容之间共享。

## 怎么用

1. 安卓在视频库右上角点「＋」直接添加 Tato 对话：已登录时选择要读取的对话，未登录时先完成邮箱登录。离线目录、设备视频和机器人入口在「我的 → 添加来源」。在其他应用里也可以用系统分享菜单把视频或原消息链接发到映迹。
2. 在「全部对话」浏览聚合内容，进入「对话」查看原群记录。每行显示已看/总数和最末消息时间，右侧可一键更新该对话。日历显示各天已索引的未看数和总数。按文件名、说明、来源、日期范围和标签筛选。
3. 默认智能预览只播放视口中间的少量短片。点「智能预览」可切换为「动态封面墙」。预览不计观看。正式播放默认累计 5 秒标记已看，点「不感兴趣」立即记为已看并切换。
4. 长按卡片选择「收藏到」，或点播放器里的书签。输入名称点「新建」，可以连续建立多个收藏夹。勾选要保存到的列表后点「完成」。双击未收藏卡片快速加入默认收藏。「全部收藏」按视频去重。点右上角的文件夹图标可改名、删除，删除时独有成员会转入默认收藏。
5. 两端都能多选视频批量收藏，也能在收藏夹里按日期、关键词和已看状态筛选。Windows 右键卡片进入多选或编辑收藏夹，左栏进入各列表。播放器内用空格暂停，A 和 D 换片，S 跳过并标记，W 和 U 设已看或未看，F 全屏，Esc 返回。
6. 安卓播放器：点画面显示或隐藏控制层，中央按钮才播放/暂停。竖屏上下滑换片；横屏左侧上下滑调亮度、右侧调音量、中间切换全屏。左右滑快进快退（默认 90 秒/屏，拖到顶部两角松手可取消），双击左右两侧快退/快进 10 秒，长按临时倍速。顶栏切换播放顺序：播完暂停、顺序播放、单条循环、列表循环。右上角下载按钮复用播放器的分块缓存，把当前视频完整保存到系统相册的「映迹」文件夹（保留原扩展名）；下载中显示进度，再点一次取消，离开播放器后继续下载。重启后会核对相册文件避免重复下载；若已在相册删除，再点一次可重新下载。

「我的 → 浏览与播放」可设置列数、预览网络、有效观看时长、分块并发、左右滑动快进时长、长按倍速、播放顺序和播放诊断。「我的 → 外观设置」可设置进度条预览大小（小/中/大，默认中）；拖动进度条时关键帧预览居中显示并按视频比例缩放。正式播放缓冲不足时会暂停后续视频预取。实际吞吐受媒体来源和网络影响，打开播放诊断后才在播放器顶部显示路数和网速。

两端均可独立使用。跨设备同步需要部署 [个人同步服务](server/README.md)。首次配对时单独保管目录恢复密钥，其他设备使用同一密钥。GitHub 定期备份单独配置私有仓库和 age 收件人。

## 数据来源

- 用户主动选择的 JSON 或 JSONL 视频目录，包括带 messages 的聊天导出、带 chats.list 的多对话导出及 history 风格的文本索引。
- [Potato Bot API](https://www.potato.im/api/bot) 仅覆盖该机器人可见的新消息。平台对 getFile 文件大小和访问权限有限制。需要独立配置有权接收消息的机器人。
- 个人账号由 Android 应用内的只读来源模块接入。邮箱验证码登录、本机会话保存、历史分页、对话内去重、跨群来源、媒体范围读取、撤回后保留和按需播放均已接入。登录会话只保存在设备私有空间，目录和观看状态可独立同步，Windows 不是运行前提。当前路线见 [Android 真实个人账号来源](specs/01a-personal-account.md)。
- 「对话」页的「主动去重」可对全部或勾选对话发起一轮五点字节采样，按对话和文件显示进度、合并、失败与待联网。已有采样的视频不再读取，结果复用现有指纹与合并关系。规则见 [10 去重](specs/10-similarity.md)。
- 具备有效 HTTPS 媒体地址的条目可按需读取。只有文字的记录可查找、标记及使用已有的原消息链接。

视频地址及封面地址只存在导入设备。跨端同步目录后，在新设备连接对应来源或重新导入同一份有地址的目录即可关联本地播放地址。

## 本地回归测试

在 Windows PowerShell 运行 [测试脚本](tools/test.ps1)。日常改动直接跑第一行，调试某个页面可按方法名筛选。

~~~powershell
./tools/test.ps1
./tools/test.ps1 -Suite UI
./tools/test.ps1 -Suite UI -Test '*playbackSettings*'
./tools/test.ps1 -Suite Core
./tools/test.ps1 -Suite All
~~~

默认先运行来源模块 Rust 单元测试（复用项目本地 `.work/cargo-home` 缓存），再运行核心库和 Android UI 测试。UI 测试用 Robolectric 在 JVM 内启动 MainActivity，使用独立 SQLite 库和合成消息，覆盖搜索、筛选、跨群去重、收藏、长按与撤销、分享确认、预览、播放设置和缺源切换。需要 JDK 21、Android SDK Platform 35 和 Build-Tools 35.0.1，首次运行联网下载依赖。无需手机、模拟器、账号或 APK 安装。仅跑 Core 可省去 Android SDK 和 Rust 工具链；`-Suite Source` 只跑来源模块 Rust 测试。

All 还会用 Rust 工具链构建本地同步服务，启用双客户端联调，并运行服务端和桌面端测试。脚本强制重跑所选 JVM 测试，复用编译缓存。失败时返回非零退出码。Gradle 报告分别位于 `android/build/reports/tests/testDebugUnitTest/index.html`、`core/build/reports/tests/test/index.html` 和 `desktop/build/reports/tests/test/index.html`。

播放器用例检查缺少播放来源时的提示、切换下一条、观看状态、点按/双击/滑动手势、横屏亮度音量手势、倍速与播放顺序持久化。硬件解码、长按触感、结束倒计时、音频焦点、实际网络吞吐与发热仍需真机验收。

## 构建

使用 JDK 21，目标字节码 17。Android 需要 SDK Platform 35、Build-Tools 35.0.1 和 NDK `27.0.12077973`，设置 ANDROID_HOME 或在未提交的 local.properties 指定 sdk.dir。Android 个人来源模块还会在 Gradle 构建时调用 `cargo ndk`，因此需要 Rust 的 `aarch64-linux-android` 目标和安装好的 `cargo-ndk`。桌面构建不需要 NDK。

NDK 安装必须包含 `toolchains/llvm/prebuilt/windows-x86_64/bin/clang.exe`。如果 Android Studio 显示已安装 NDK 但该文件不存在，说明 SDK 工具文件不完整，应在 SDK Tools 中卸载后重新安装。

~~~powershell
./gradlew.bat -PcoreOnly :core:test
./gradlew.bat -PandroidOnly :android:assembleDebug
./gradlew.bat -PdesktopOnly :desktop:createDistributable
~~~

Windows 真机部署时，连接已授权 USB 调试的 arm64 手机，在仓库根目录用 PowerShell 运行 [部署脚本](tools/deploy-android.ps1)。

~~~powershell
./tools/deploy-android.ps1
~~~

默认构建同一批次的两个 APK，只安装并启动橙色图标「映迹·调试」。调试版沿用原登录验收包的应用 ID，日常版「映迹」沿用原包名和本机签名。两者独立保存账号、目录、缓存和同步配对，下载和截图分别进入同名相册。调试版若主动配对同一 VPS，目录变更会跨端同步。

实机验收通过后，执行以下命令更新日常版。

~~~powershell
./tools/deploy-android.ps1 -Promote
~~~

发布时读取 .work/android-candidate 中同批生成的日常 APK，核对手机调试版和日常候选包的 SHA-256 后原位安装。若重新构建候选包导致版本不匹配，请重新部署调试版并验收。加 -CheckOnly 可以只做校验。保留本机 Android debug 签名密钥，换电脑构建时需要同一密钥才能原位更新。

日常增量构建加 `-NoClean`，只安装和校验加 `-NoLaunch`，连接多台设备时加 `-Serial 设备序列号`。参数可以组合使用。

### 真机测试会话与本地日志

需要边操作手机边观察问题时，用测试会话脚本代替手动拼接 ADB 命令。脚本只在本机运行，所有证据保存在仓库的 `.work/android-tests/<时间>/`，不会上传日志、视频、账号或会话文件。

```powershell
# 构建、安装、启动「映迹·调试」，并持续记录 logcat
./tools/android-session.ps1 -Action Launch -Serial 10AG280YRH004QR

# 不重新构建，直接启动手机上已经安装的包
./tools/android-session.ps1 -Action Launch -NoBuild -Serial 10AG280YRH004QR

# 在另一个 PowerShell 窗口实时查看当前会话
./tools/android-session.ps1 -Action Tail

# 完成操作后停止采集，并补齐设备、包信息、内存和应用诊断日志
./tools/android-session.ps1 -Action StopLog

# 不启动采集会话，直接拉取当前应用诊断日志并打印最近的同步/错误行
./tools/android-session.ps1 -Action PullDiagnostics -Serial 10AG280YRH004QR

# 只读日常版日志
./tools/android-session.ps1 -Action PullDiagnostics -Daily -Serial 10AG280YRH004QR
```

启动命令返回后，`logcat.txt` 仍会持续写入，手机上复现问题时不需要重新运行测试。`app-diagnostics.txt` 是应用在 `noBackupFilesDir` 内写入的本机诊断文件，包含启动、来源读取、同步、收藏、导入、播放器和未捕获异常的阶段信息。日志会自动轮转，单个应用日志保留约 2 MiB。

所有设备验收入口均使用调试版。原有 -IsolatedAccount 参数仍可使用。album 需要额外传入群名。preview 使用调试版已授权的视频来源。

```powershell
./tools/android-session.ps1 -Action Instrument -Mode play -NoBuild -Serial 10AG280YRH004QR
./tools/android-session.ps1 -Action Instrument -Mode seek -Serial 10AG280YRH004QR
./tools/android-session.ps1 -Action Instrument -Mode preview -Serial 10AG280YRH004QR
./tools/android-session.ps1 -Action Instrument -Mode album -Group "测试群名称" -Serial 10AG280YRH004QR
./tools/android-session.ps1 -Action Instrument -Mode seed -IsolatedAccount -Serial 10AG280YRH004QR
```

`Instrument` 会保存 `instrumentation.txt`、安装输出和设备快照，失败时仍然保留会话目录。需要反馈问题时，优先提供会话目录中的 `instrumentation.txt`、`app-diagnostics.txt` 和相关时间段的 `logcat.txt` 片段即可。可用 `-Action Status` 查看采集是否仍在运行。

部分 vivo 系统会在 ADB 安装时显示“继续安装”。脚手架会先唤醒屏幕并解除无密码锁屏，再识别系统安装器里的确认按钮并自动点击，安装过程最多等待 3 分钟。若设备有锁屏密码或停留在其他系统弹窗，脚本会保留会话目录并给出超时文件位置。日常安装加 `-NoLaunch` 时不会自动打开应用，拉日志前需要先手动启动过一次应用。

Windows 端在「播放器和缓存」选择 64 位 libmpv-2.dll，或在本机设置 TATO_LIBMPV。动态预览使用 PATH 上的 ffmpeg。目录默认位于当前用户的 LocalAppData/TatoRecord，可用 TATO_RECORD_DIR 指定隔离目录。

先在 server 目录构建 Rust 服务可启用双客户端联调测试。设置 TATO_BENCH=1 启用 10 万条目录性能测试。设置 TATO_TEST_MPV 和 TATO_TEST_CLIP 可验证 libmpv 实际播放、暂停和拖动。详见 [开发规格和验收用例](specs/README.md)。

### 目录示例

```json
[
  {
    "chat_id": "channel-1",
    "chat_name": "自然摄影",
    "message_id": "101",
    "date": "2026-01-01T08:00:00Z",
    "caption": "海岸",
    "media_id": "sample-file-1",
    "video_url": "https://example.invalid/clip.mp4",
    "thumbnail": "https://example.invalid/poster.jpg",
    "width": 1920,
    "height": 1080,
    "duration_ms": 24000
  }
]
```

示例地址为占位。仅在来源能保证同一文件标识稳定时填写 media_id，重新编码或替换文件时请更新标识或 revision。date 可以是 Unix 秒、毫秒或 ISO 8601 时间。编辑记录用 edit_date 标出更新时刻，明确撤回时设 deleted 为 true 并保留原媒体元数据。

项目处于开发中。请将个人导出、令牌和本地数据保存在代码仓库之外。
