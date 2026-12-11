# Smooth Motion Player

24/30fps 本地视频 → 60fps 实时插帧的安卓播放器，基于
[Ivorisnoob/smoothmotion-android](https://github.com/Ivorisnoob/smoothmotion-android) 的 fork。

- **Fork**: https://github.com/hkym1677/smoothmotion-android
- **APK**: `/sdcard/Download/smoothmotion/SmoothMotionPlayer-debug.apk`
- **基线 APK**: `/sdcard/Download/smoothmotion/sample-debug.apk`（`:sample` 原样编译，证明库没坏）

## 已验证（vivo V1824A / Android 11 / Adreno 640 / 60Hz）

| 项 | 结果 |
|---|---|
| 状态行 | `补帧: 24 → 60 fps` ✅ |
| GPU | `Adreno (TM) 640 \| OpenGL ES 3.2 V@0502.0` ✅ |
| 引擎 | `Motion engine: compute (GLES 3.2)` ✅ |
| 计数器 | `source=24.00fps out=60fps target=60 screen=60Hz drawn=4937 dropped=0 pairs=2503` ✅ |
| 开关即时生效 | 关 → `关闭`，开 → `24 → 60 fps`，无重建无卡顿 ✅ |
| 60fps 源 | 正确回退 `不需要：片源已是 60 fps` ✅ |
| 2x 倍速 | 输出仍 `out=60fps dropped=0`，补帧不受影响 ✅ |
| 观感 | 用户确认 1080p24 有明显顺滑提升，GPU 占用 60-80% ✅ |

## 架构

- 新建 `:app` 模块，**`:sample` 一行没动**，作为回归基线
- 依赖走 `implementation(project(":smoothmotion-ui"))`（本地模块，不走 JitPack）
- minSdk 24、单 Activity + ViewBinding、无 Compose
- 编译在 GitHub Actions（`.github/workflows/build.yml`），手机只装 APK

## 集成顺序（一步都不能换）

```kotlin
player = ExoPlayer.Builder(this).build()                   // 1. 建播放器
smoothMotion = SmoothMotion.install(player, this, config)   // 2. prepare() 之前
binding.playerView.player = player                         // 3. 先设 player
binding.playerView.bindSmoothMotion(smoothMotion)          //    再 bind
// 4. 销毁：unbindSmoothMotion() → smoothMotion.release() → player.release()
```

`docs/TRAPS.md` 的硬约束全部遵守：装了 effect 后不读 `player.videoSize`；
`install/attach/enabled/maxFps/release` 全在主线程；一播放器一实例；
没有 `setVideoEffects()` 调用（CI 里有 grep 门禁）。

## 功能清单

| 优先级 | 功能 | 状态 |
|---|---|---|
| P0 | 选本地文件 | ✅ `OpenDocument` + `takePersistableUriPermission` |
| P0 | 播放控制条 / 进度条 | ✅ `PlayerView` 自带 controller |
| P0 | 补帧开关 + 状态行 | ✅ 中文状态行 |
| P1 | 字幕 | ✅ 外挂（SRT/ASS/VTT/TTML）+ 内嵌轨切换 |
| P1 | 音轨切换 | ✅ 多音轨菜单 |
| P2 | 倍速 | ✅ 0.5x~3x，状态行显示当前倍速 |
| P2 | 画面比例 | ✅ 适应/裁剪/拉伸/固定宽高，记忆设置 |
| P3 | 手势 | ⬜ 未做 |

## 云端编译

```bash
cd /root/sm                          # 本地工作副本
git push fork main                    # 自动触发 build
python3 /root/getapk.py <run_id>      # 查最新 run → 下 artifact → 解压 APK 到 Download
```

Token 在 `/root/.ghtok`（600）。

## 踩过的坑

- **`buildString {}` 里访问 `Active` 的字段会编译失败**：隐式接收者是 `StringBuilder`，
  把 smart-cast 的 `status` 挡住了。要先用 `val active = status` 接一下。
- **CI 每次用新调试密钥**，覆盖安装报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，必须先 `pm uninstall`。
- **vivo 安装器会弹「继续安装」**，`install-commit` 报 `INSTALL_FAILED_ABORTED`，点一下即可。
- **`adb install` 走 `/sdcard` 会被拒**（fuse 标签），先 `cp` 到 `/data/local/tmp/`。
- **`git push` 可能连不上 github.com**（443 超时），可改用 `python3 /root/apipush.py` 走 API 推送。
- **判断源帧率别靠文件名**：用 `/root/atomtree.py` 读 `stts`/`mdhd` 算。`bbb24.mp4` 实为 60fps，
  真 24fps 测试片是 `sintel24fps.mp4`（1253 帧 / 52s）。
