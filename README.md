<div align="center">

<img src="docs/assets/logo.svg" width="88" height="88" alt="milltinamusic" />

# milltinamusic

网易云音乐第三方 Android 客户端，Kotlin + 原生 View 编写，界面支持中文 / English。

<a href="https://github.com/CaramelMacchiatocoffee/milltinamusic/releases/latest"><img src="https://img.shields.io/github/v/release/CaramelMacchiatocoffee/milltinamusic?style=flat-square&color=222222" alt="release" /></a>
<a href="https://github.com/CaramelMacchiatocoffee/milltinamusic/releases"><img src="https://img.shields.io/github/downloads/CaramelMacchiatocoffee/milltinamusic/total?style=flat-square&color=222222" alt="downloads" /></a>
<img src="https://img.shields.io/badge/Android-13%2B-222222?style=flat-square&logo=android&logoColor=white" alt="Android 13+" />
<img src="https://img.shields.io/badge/Kotlin-Views-222222?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin" />
<a href="LICENSE"><img src="https://img.shields.io/github/license/CaramelMacchiatocoffee/milltinamusic?style=flat-square&color=222222" alt="license" /></a>

**[下载 APK](https://github.com/CaramelMacchiatocoffee/milltinamusic/releases/latest)** &nbsp;·&nbsp; **[功能](#功能)** &nbsp;·&nbsp; **[编译](#编译)** &nbsp;·&nbsp; **[反馈](https://github.com/CaramelMacchiatocoffee/milltinamusic/issues)**

<br />

<img src="docs/screenshots/home.jpg" width="30%" alt="首页" />
&nbsp;
<img src="docs/screenshots/heartbeat.jpg" width="30%" alt="心动模式" />
&nbsp;
<img src="docs/screenshots/settings.jpg" width="30%" alt="设置" />

<sub>首页 · 心动模式 · 设置<br />心动模式截图里的「梵高星空」播放器是网易云的付费装扮，素材不在本仓库里。</sub>

</div>

<br />

## 功能

- 首页推荐和官方一致
- 心动模式、私人漫游
- 最高 Hi-Res 音质
- 网易云播放器装扮
- 评论、私信
- 中文 / English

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
