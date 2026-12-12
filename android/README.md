# FieldWeave for Android

FieldWeave 适用于 Android 8.0 及以上。界面与 DSP 运行在本机，支持简体中文和英文。

## 工作台

- 手机将声场、可横滑的 HRTF 芯片、旋钮台和播放器放在同一屏。中心与互馈、输出与 FIR 参数可展开。
- 600–839 dp 窗口使用双栏。840 dp 起使用三栏，左侧是内容模式、预设与精细调节，中间是画布和五个主旋钮，右侧是播放器、互馈和输出。
- 声场用 OpenGL ES 3.0 绘制 Swift 版的四层几何。绘图能力受限的设备使用静态 Canvas 回退。可从「显示」调整动态、轮廓、网格、深度、辉光与频段显隐。
- 频率图叠加目标 PCHIP 曲线与当前 FIR 的实测响应。拖动五个锚点可修改目标，松手提交编译。端点只调宽度。旋钮用垂直拖动调节，双击可复位。
- c01–c07 复用 Swift 版预设与原始脉冲响应。默认是 c01／HUTUBS pp35。选择供体会启用虚拟扬声器模式，并保留当前宽度、中心声像和前级增益调节。

打开本地音频文件后即可播放和切换 DSP／原声。耳机输出走 Android 当前媒体路由，离开前台时暂停。展开「输出与 FIR」可渲染立体声 WAV。渲染使用当前 DSP 设置，输出 32 位浮点立体声，并保留 FIR 尾音。

## 免 Root 处理其他应用的声音

Android 10 及以上提供两种入口。先将耳机音量调低，特别是切换原声或停止接管前。自动余量可能让处理声比播放器原声轻很多。

### 优先使用播放器会话接管（实验功能）

1. 在播放器里播放音乐，从它的「均衡器」或「系统音效」打开 FieldWeave。播放器需要通过 [Android 音效面板接口](https://developer.android.com/reference/android/media/audiofx/AudioEffect#ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL)提供有效的播放会话，系统也需要允许选择第三方音效面板。
2. 在「播放器会话接管」里核对应用包名，点「授权并开始」。允许录音并确认系统共享。通知权限用于显示快捷停止按钮。
3. 出现「原声已衰减」后，FieldWeave 正在处理这个应用共享的声音。可以切换七组 HRTF、调节参数或回到播放器。点「DSP」听播放器原声，点「原声」重新接管。点方形停止键或通知里的「停止监听」结束。
4. 切换到不同播放器，或原播放器重建了播放会话时，需要重新从它的均衡器进入。若播放器没有这一入口，可使用下方的系统音频监听。

此模式把采集范围限定为调用方 UID。收到非静音信号后，通过 [DynamicsProcessing](https://developer.android.com/reference/android/media/audiofx/DynamicsProcessing) 请求将该播放器提供的单个会话衰减 96 dB，另用 AudioTrack 输出处理声。只对当前会话生效，不调整系统媒体音量。旁路、信号中断或停止时释放音效。设备不支持、其他音效已占用、硬件直通或播放器同时使用多个会话时，可能无法隔离原声。界面显示的是音效接口的状态，无法测量耳机最后听到的混音。

### 系统音频监听

从播放栏的波形图标或「DSP 设置 → 系统音频监听」进入。点「授权并开始」，再切到音乐应用或游戏播放。返回 FieldWeave 后点波形图标可查看实际输出设备和左右声道峰值。底栏「等待可共享音频」表示还没收到有效信号。

- Android 的 [AudioPlaybackCapture](https://developer.android.com/media/platform/av-capture) 复制允许共享的音频，来源仍会播放。默认输出会叠加原声和有延迟的处理声，可能产生回声。切到「原声」会静音 FieldWeave 的副本。
- 连接蓝牙、有线耳机或 USB 音频设备后，可指定 FieldWeave 的输出。系统若拒绝指定路由或设备断开，监听会停止。这个选择无法改变来源应用的输出。部分三星设备支持[单独播放应用程序声音](https://www.samsung.com/us/support/answer/ANS10003294/)，可把 FieldWeave 指向蓝牙耳机，将主输出留在本机。请确认两路确实分开。
- 只支持同一用户空间内允许采集的媒体、游戏和未分类的播放音频。通话、禁止采集的应用和受保护音轨无法接管。系统级 [REMOTE_SUBMIX](https://developer.android.com/reference/android/media/MediaRecorder.AudioSource#REMOTE_SUBMIX) 改道需要系统组件权限，普通安装的 APK 无法替换整机混音器。

两种模式都按次请求 Android 的录音与投屏授权。应用只创建播放音频输入，在本机以 48 kHz 立体声处理，不打开麦克风、不创建屏幕画面流、不将监听音频写入文件或上传。切到其他应用后前台服务继续运行。停止、系统撤销共享、拔出耳机触发系统断开通知或打开本地音频文件时结束监听。重新开始需要再次授权。Android 8 和 9 仍可使用本地播放与 WAV 渲染。

## 构建

使用 JDK 17 和 Android SDK Platform 35。在仓库根目录执行以下命令。

```sh
cd android
./gradlew :app:assembleDebug :app:lintDebug
```

Gradle 项目可直接用 Android Studio 打开。调试签名 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。构建时直接从 Swift 项目打包 `PersonalHRTF/` 和 `CenterElevation/`，数据来源及许可随包提供。

### 跨应用回归检查

单独的 androidTest APK 包含测试播放器，与 FieldWeave 分属两个 UID。此播放器不会进入安装包。以下示例仅在选定的 Android 10+ 测试模拟器上运行。它播放 90 秒的 1 kHz 左声道测试音，先调低监听音量。

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
export ANDROID_SERIAL=emulator-5572
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am start -S -n com.fieldweave.android.test/.ToneActivity --ez panel true
```

- 授权后选 c01，查看输出峰值。左声道单音经过 HRTF 后应在两耳都有信号。使用外部输出测量，切至原声及结束监听后应恢复左声道单音。应用内峰值只代表处理支路。
- 在上面的启动命令末尾追加 `--ez block true`。应显示等待音频，原声照常播放，系统音效链里不应出现本次会话的衰减器。
- 省略 `--ez panel true`，从 FieldWeave 的波形按钮手动开始。核对叠加提示、切换应用、预设变更、停止通知、重新授权以及打开本地文件。
