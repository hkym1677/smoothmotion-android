# Smooth Motion Player —— 阶段 0/1 已完成

24/30fps 本地视频 → 60fps 实时插帧的安卓播放器，基于
[Ivorisnoob/smoothmotion-android](https://github.com/Ivorisnoob/smoothmotion-android) 的 fork。

- **Fork**: https://github.com/hkym1677/smoothmotion-android
- **APK**: `/sdcard/Download/smoothmotion/SmoothMotionPlayer-debug.apk`（已装到本机并实测通过）
- **基线 APK**: `/sdcard/Download/smoothmotion/sample-debug.apk`（` :sample` 原样编译，证明库没坏）

## 真机实测结果（vivo V1824A / Android 11 / Adreno 640 / 60Hz）

| 项 | 结果 |
|---|---|
| 状态行 | `Smooth motion: 24 → 60 fps` ✅ |
| GPU 日志 | `Adreno (TM) 640 \| OpenGL ES 3.2 V@0502.0` ✅ |
| 引擎 | `Motion engine: compute (GLES 3.2)` ✅ |
| 计数器 | `source=24.00fps out=60fps target=60 screen=60Hz drawn=504 emitted=631 dropped=0 pairs=252` ✅ |
| 开关即时生效 | 关 → `Off`，开 → `24 → 60 fps`，无重建无卡顿 ✅ |
| 60fps 源 | 正确回退 `Not needed: already 60 fps` ✅ |

阶段 1 的分水岭已经过了：这台机器绕开了 Vulkan 1.3 的门槛。

## 架构（按原方案执行）

- 新建 `:app` 模块，**`:sample` 一行没动**，作为回归基线
- 依赖走 `implementation(project(":smoothmotion-ui"))`（本地模块，不走 JitPack）
- minSdk 24、单 Activity + ViewBinding、无 Compose
- 编译在 GitHub Actions（`.github/workflows/build.yml`），手机只装 APK

## 集成顺序（一步都不能换）

```kotlin
player = ExoPlayer.Builder(this).build()              // 1. 建播放器
smoothMotion = SmoothMotion.install(player, this, config)  // 2. prepare() 之前
binding.playerView.player = player                    // 3. 先设 player
binding.playerView.bindSmoothMotion(smoothMotion)     //    再 bind
// 4. 销毁：unbindSmoothMotion() → smoothMotion.release() → player.release()
```

`docs/TRAPS.md` 里 8 条硬约束全部遵守：装了 effect 后不读 `player.videoSize`；
`install/attach/enabled/maxFps/release` 全在主线程；一播放器一实例；
没有 `setVideoEffects()` 调用（CI 里还加了 grep 门禁）。

## 云端编译（一条命令）

```bash
cd /root/sm   # 本地工作副本（/sdcard/工作区/smoothmotion/sm 是同一份）
git add -A && git commit -m "..." && git push fork main   # 自动触发 build
# 之后：查 run → 下 artifact → 解压 APK
```

Token 存在 `/root/.ghtok`（600 权限），remote `fork` 已带凭据。

## 下一步（阶段 2，按优先级）

| 优先级 | 功能 | 现状 |
|---|---|---|
| P0 | 选本地文件 | ✅ `OpenDocument` + `takePersistableUriPermission` |
| P0 | 播放控制条 | ✅ `PlayerView` 自带 controller |
| P0 | 补帧开关 + 状态行 | ✅ |
| P1 | 进度条拖动 | ✅ controller 自带 |
| P1 | 字幕 | ⬜ `MediaItem.SubtitleConfiguration` |
| P1 | 音轨/字幕轨切换 | ⬜ `currentTracks` |
| P2 | 倍速 / 画面比例 | ⬜ |
| P3 | 手势 | ⬜ |

## 坑位备忘

- `adb install` 走 `/sdcard` 会被 `system_server` 的 fuse 标签拒绝：先 `cp` 到 `/data/local/tmp/`
- `pm install` / `cmd package install-commit` 会卡住 shell 超时，但实际仍在装，等 20s 后 `pm list packages` 复查即可
- 本机 `/sdcard/Movies` 里的测试片：`sintel24fps.mp4`（真 24fps，1253 帧 / 52s）、`bbb24.mp4`（实为 60fps）
- 判断源帧率别靠文件名，用 `/root/atomtree.py` 读 `stts`/`mdhd` 算
