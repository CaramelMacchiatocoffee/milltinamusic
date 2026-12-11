# milltinamusic

网易云音乐第三方 Android 客户端，Kotlin + 原生 View 编写，界面支持中文 / English。

下载：[Releases](https://github.com/CaramelMacchiatocoffee/milltinamusic/releases/latest) 里的 APK，需要 Android 13 及以上。

| 首页 | 心动模式 | 设置 |
|---|---|---|
| <img src="docs/screenshots/home.jpg" width="260"> | <img src="docs/screenshots/heartbeat.jpg" width="260"> | <img src="docs/screenshots/settings.jpg" width="260"> |

心动模式截图里的「梵高星空」播放器是网易云的付费装扮，素材不在本仓库里。

## 功能

- 首页：每日推荐、推荐歌单、猜你喜欢、雷达歌单等，按官方 Android 客户端的方式请求，推荐内容和官方一致
- 歌单、专辑、歌手页，歌单内搜索，新建 / 编辑 / 删除自己的歌单，收藏歌单
- 播放：标准到 Hi-Res 音质、心动模式、私人漫游、滚动歌词、播放列表、通知栏控制
- 评论：推荐 / 最热 / 最新，点赞、回复、楼层回复
- 我的消息：私信（可发送）、评论、@我、通知
- 个人主页：等级、VIP、听歌排行、勋章，编辑资料和头像
- 搜索：单曲、歌手、专辑、歌单，搜索历史
- 设置：主题、圆角大小、背景图片、音质、语言（跟随系统 / English / 中文）、布局方向（跟随系统 / 从左到右 / 从右到左）

## 编译

需要 Android SDK（compileSdk 34）和 JDK 17，手机需要 Android 13 及以上。

```sh
./gradlew assembleRelease
```

没有 `key.properties` 时用调试签名。要用自己的签名，在项目根目录放一个 `key.properties`：

```properties
storeFile=/path/to/your.jks
storePassword=...
keyAlias=...
keyPassword=...
```

## License

[MIT](LICENSE)
