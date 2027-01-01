# tato-talk-record · Agent Rules

- 排查问题时只读日志文件，不要去看用户提供的截图。

## Android 实机测试与日常更新

- 开发部署、调试、插桩和实机验收统一使用橙色图标的「映迹·调试」（com.scholarpei.tatorecord.acceptance）。默认运行 `./tools/deploy-android.ps1`，测试会话使用 `./tools/android-session.ps1`。执行 ADB 操作前核对目标包名。
- 日常版「映迹」（com.scholarpei.tatorecord）保留用户数据。禁止对日常版执行插桩、清数据、卸载或安装测试包。按需读取日常版日志用 `./tools/android-session.ps1 -Action PullDiagnostics -Daily`。调试版独立登录，默认不接入日常同步库。
- 仅在调试版完成实机验收、用户确认发布后执行 `./tools/deploy-android.ps1 -Promote`，原位更新日常版。使用同批构建的候选包，SHA-256 不匹配时重新部署调试版并验收。单元测试和构建成功不能代替实机验收。
