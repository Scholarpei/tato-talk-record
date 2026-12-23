# 01a · 真实个人账号授权与来源能力

**目标**　让用户在 Android 上通过 Tato/Potato 官方客户端完成授权，并把授权账号安全地绑定到映迹。授权结果必须先经过能力探测，再决定是否展示对话索引入口。

## 已确认的官方能力

官方登录文档使用 OAuth 2.0 `authorization_token` 模式。Android 端需要官方客户端配合，SDK 通过 `Login.launchClientLogin(...)` 发起授权，回调返回 `AuthToken`。公开的开放接口目前列出用户信息和 `refreshToken`。用户信息返回 `open_id`、`union_id`、用户名、手机号、国家码和头像，示例 token 的 scope 是 `userinfo`。

官方公开文档没有列出个人账号的对话列表、历史消息、消息附件、缩略图或媒体范围读取接口。登录成功因此只证明账号身份已授权，不能单独建立视频目录。

官方登录文档　<https://www.potato.im/api/loginSDK?lang=zh>

Android SDK 下载地址　<https://oauth.pname.im/static/doc/download/potato_sdk_android.zip>

Bot API 文档　<https://www.potato.im/api/bot>

## 实现阶段

### A · 账号绑定

1. 在 Potato 开发者中心注册并审核 Android 应用，取得 `client_id` 和 `client_secret`。
2. 将官方 SDK 作为未提交的本地依赖接入 Android。Manifest 注册 `im.potato.potato_sdk.LoginActivity`，登录按钮调用 `Login.launchClientLogin`。
3. 在 Activity 回调中只接收 SDK 返回的 token 状态和过期时间。用户拒绝、未安装官方客户端、网络错误和授权失败分别显示可恢复状态。
4. token 通过 HTTPS 发送到用户自己的同步服务，由服务端使用 `client_secret` 调用 `userinfo`。 `client_secret` 不进入 APK、SQLite、同步日志或 GitHub 备份。
5. Android 使用 Keystore 保存短期 token。同步服务只保存经过验证的不透明账号引用和授权状态。退出授权时清除设备 token，停止该账号的任务和临时媒体地址。

### B · 能力探测

绑定成功后执行一次只读探测，记录公开接口实际返回的 scope、账号引用和可用操作。只有同时具备对话列表、历史分页、媒体引用和封面或片段读取能力，才显示「建立 Tato 历史索引」。只有 `userinfo` 时显示「账号已绑定」，继续使用目录导入、系统分享或 Bot 来源。

### C · 个人历史来源

只有官方书面文档或审核后的 SDK 明确提供以下方法，才实现个人历史适配器：

- 分页列出当前账号可见对话
- 按对话取得历史消息和编辑、撤回事件
- 取得视频稳定文件引用、缩略图引用和版本
- 按范围读取原视频，支持取消、版本校验和随机拖动

适配器映射到现有 `Source.kt` 的 `Dialog`、`HistoryPage`、`Video` 和 `Item`。原始账号 token 只在设备本地或授权服务端使用，不能作为多端同步数据。

## 当前可用替代路径

- 用户在官方客户端导出 JSON/JSONL，映迹用系统文件选择器导入。已有目录、观看状态、收藏夹和同步能力可直接使用。
- 专用 Bot 只能读取 Bot 收到的新消息。官方文档说明 `getUpdates` 是 Bot 的 incoming updates，更新最多保留 24 小时，不能代替个人账号历史扫描。 `getFile` 目前限制 Bot 文件下载不超过 100MB。
- 用户主动分享视频或原消息链接可以进入本地目录。链接本身不等于可读取历史，仍需来源权限和有效媒体地址。

## 验收

- **ACCOUNT-01**　未安装官方客户端时，登录入口给出安装提示，不崩溃，不保存半成品 token。
- **ACCOUNT-02**　用户拒绝、网络失败和过期 token 都能重试。日志不出现 token、手机号或 `client_secret`。
- **ACCOUNT-03**　授权成功后能在自己的服务端验证 `userinfo`，显示脱敏账号引用。重启和同步不会复制 token。
- **ACCOUNT-04**　只有 `userinfo` scope 时，应用明确显示「账号已绑定，暂无个人历史接口」，不会伪造对话列表或历史索引。
- **ACCOUNT-05**　获得官方历史接口后，先以一个公开对话、三页消息和四种视频形态验证，再开放批量索引。

## 需要用户提供的外部条件

用户只需要在官方开发者中心完成应用注册和审核，并把 `client_id` 放入本机未提交配置。 `client_secret` 放在自己的 VPS 环境变量或本机受限配置中，不要在聊天中发送密码、验证码、token、AuthKey 或 secret。官方 SDK 下载地址当前由服务器返回证书 `NotTimeValid`，因此 SDK 文件尚未加入仓库，待本地能安全取得官方包后再接入编译。
