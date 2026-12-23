# Tato Talk Record

面向多个对话的个人视频目录。聚合墙按内容合并重复来源，在原对话中保留每条消息。播放进度按文件记录，已看、收藏和「不感兴趣」在确认相同的内容之间共享。

## 数据来源

- 用户主动选择的 JSON 或 JSONL 视频目录，包括带 messages 的聊天导出、带 chats.list 的多对话导出及 history 风格的文本索引。
- [Potato Bot API](https://www.potato.im/api/bot) 仅覆盖该机器人可见的新消息。平台对 getFile 文件大小和访问权限有限制。需要独立配置有权接收消息的机器人。
- 具备有效 HTTPS 媒体地址的条目可按需读取。只有文字的记录可查找、标记及使用已有的原消息链接。普通账号全量历史的直接接入仍待授权接口验证。

视频地址及封面地址只存在导入设备。跨端同步目录后，在新设备连接对应来源或重新导入同一份有地址的目录即可关联本地播放地址。

## 开发

JDK 21，目标字节码 17。Windows 独立运行共享模块测试用 `./gradlew.bat -PcoreOnly :core:test`。详见 [开发顺序和验收用例](specs/README.md)。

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
