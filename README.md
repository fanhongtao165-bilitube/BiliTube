# BiliTube

YouTube 风格的 Bilibili 第三方 Android 客户端。非官方应用，与哔哩哔哩无任何隶属或合作关系。

官网：https://fanhongtao165-bilitube.github.io/BiliTube/

## 下载

到 [Releases](https://github.com/fanhongtao165-bilitube/BiliTube/releases) 下载最新 APK（Android 7.0+，约 87KB）。

## 功能

- 液态玻璃 / Material You (MD3) 双风格，深色/浅色/跟随系统
- 主题分区：默认 / 蔚蓝档案（天蓝白、光环、启动动画），与风格自由组合
- 风格：液态玻璃 / Material You / YouTube 原版（含浅色模式）
- 直播（弹幕互动）、用户搜索、UP 合集/收藏夹/动态、等级徽章
- 首次打开用户协议与免责声明确认、自动检查更新
- 联系作者：fanhongtao165@gmail.com
- 官网：https://fanhongtao165-bilitube.github.io/BiliTube/
- ~~TV 版~~：已于 2027-01-01 下架。维护精力有限且使用人数较少，为集中精力做好手机版，TV 版停止维护并移除下载；已安装的 TV 版不受影响，但不再更新。
- 弹幕：观看、发送、字号与透明度调节
- 横屏全屏：倍速、清晰度、弹幕开关、评论侧栏
- 视频 / 番剧 / 影视搜索，PGC 剧集页
- 登录后：点赞、投币（1/2 枚）、收藏、关注、私信、评论
- 评论折叠面板、搜索历史、图片大图查看与下载

## 桌面版

```bash
python3 server.py   # http://127.0.0.1:8765
```

## 构建 APK

需要 JDK 17 + Android SDK（platform android-34、build-tools 34），
然后运行 `android/build-apk.sh`（签名密钥需自备，脚本内路径可改）。

## 协议

使用本应用即代表同意官网公布的《用户协议》与《免责声明》。

## 蔚蓝档案主题实机

![首页](docs/img/ba-home.jpg)

![主题设置](docs/img/ba-settings.jpg)
