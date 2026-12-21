# EhViewer CN SMB

基于 [xiaojieonly/Ehviewer_CN_SXJ](https://github.com/xiaojieonly/Ehviewer_CN_SXJ) 的 E-Hentai/ExHentai Android 客户端，**添加 SMB 远程存储支持**。

---

## 特性

- ✅ 画廊下载到 SMB 服务器（Windows SMB 共享 / TrueNAS / NAS / 任何支持 SMB 2.0/3.0 的设备）
- ✅ 从 SMB 服务器流畅阅读已下载画廊：
  - **画廊目录清单缓存**（5 分钟 TTL，消除逐扩展名探测 RTT）
  - **128 MiB 本地磁盘 LRU 缓存**（原子写入防残图，翻页与回翻秒开）
  - **3 线程并发顺序预加载**（跟随「设置 → 下载 → 预加载图片」配置，最高支持 20 页，前台阅读优先让路）
- ✅ **SMB 路径安全净化**：自动按完整 UTF-8 码点截断至 200 字节、过滤非法字符与末尾句点，避免 TrueNAS/Samba 路径上限报错，同时懒探测向下兼容历史 201–216 字节旧目录
- ✅ 内置 SMB 文件浏览器（连接测试、目录选择、新建文件夹）
- ✅ 凭证加密存储（EncryptedSharedPreferences + AES256_GCM）
- ✅ **多服务器支持**：配置多个 SMB 服务器，支持故障自动/手动切换
- ✅ **快速健康检测**：2 秒超时检测 SMB 服务器可达性
- ✅ 基于原版 `Ehviewer_CN_SXJ v2.0.2.11`，所有原版功能完整保留

## 使用

1. 下载安装 APK
2. 进入 **设置 → 下载设置 → SMB Remote Storage**
3. 开启 **Enable SMB storage**
4. 点击 **Manage SMB servers**
5. 点击 **Add SMB server** 添加服务器
6. 填入服务器地址、共享名、凭据，点击 **Connect**
7. 浏览目录并选择下载根目录 → **Select this directory**
8. 可添加多个服务器，开启 **Auto-switch server** 启用自动故障切换
9. 如需调整 SMB 阅读预加载页数，可在 **设置 → 下载 → 预加载图片** 中调整

## Build

Windows

```bash
> git clone https://github.com/melon0918/Ehviewer_CN_SMB.git
> cd Ehviewer_CN_SMB
> .\gradlew.bat :app:assembleAppReleaseDebug
```

Linux

```bash
$ git clone https://github.com/melon0918/Ehviewer_CN_SMB.git
$ cd Ehviewer_CN_SMB
$ ./gradlew :app:assembleAppReleaseDebug
```

APK 在 `app/build/outputs/apk/appRelease/debug/` 目录下。

## 技术栈

- **SMB 协议**: [SmbJ 0.13.0](https://github.com/hierynomus/smbj) (纯 Java SMB2/3 实现，1 MiB 读写缓冲 + 多协议协商)
- **凭证加密**: AndroidX Security Crypto (EncryptedSharedPreferences)
- **文件抽象**: UniFile 层 (`SmbFile` 继承 `UniFile`，与 `RawFile` 同级)

详细技术文档见 [docs/technical-design.md](docs/technical-design.md)。

## 与原版的差异

| 差异 | 说明 |
|------|------|
| 包名 | `com.ehviewer.smb`（Debug 版 `com.ehviewer.smb.debug`） |
| 新增文件 | `SmbFile.java`, `SmbReadCache.java`, `SmbConnectionManager.java`, `SmbUriHandler.java`, `SmbServerConfig.java`, `SmbConfigActivity.java`, `SmbServerListActivity.java` |
| 修改文件 | `Settings.java`, `EhApplication.java`, `DownloadFragment.java`, `MainActivity.java`, `AboutFragment.java`, `UpdateDialog.kt`, `build.gradle`, `AndroidManifest.xml`, `strings.xml`, `arrays.xml` |
| 遵循约束 | `SpiderDen.java`, `DownloadManager.java`, `SpiderQueen.java`, `GalleryProvider2.java`, `FileUtils.java` 零侵入未修改 |

## 已知限制

- `Image.decode()` JNI 需要 `FileInputStream`，SMB 图片需先拉取到本地 `smb_read_cache`（128 MiB LRU）或临时文件后解码
- 不支持 `createRandomAccessFile()`（SMB 协议无随机访问语义）
- Android StrictMode 已调整为 `penaltyLog`，主线程 SMB 操作不崩溃但会在日志中记录
- 旧 SMB 连接延迟 15 秒清理（避免中断进行中的读取）

## Changelog

### v2.3 (基于上游 2.0.2.11)

- **上游同步**：基底从 `2.0.1.8` 升级至 `Ehviewer_CN_SXJ 2.0.2.11`（涵盖表站图床 Host 修复、详情页新版雪碧图预览裁切与 Headers 修复、下载页与归档下载重构、DNS 超时/换源与 JNI 泄漏修复、AGP 升级至 `9.5.3` / Gradle `9.6.0`）
- **SMB 长标题路径修复**：新增 `SmbFile` 路径分量安全净化（默认 200 UTF-8 字节上限、过滤控制字符/非法符号/孤立代理项、剥离末尾空格与句点），解决 TrueNAS/Samba 213 字节目录名限制导致的 `STATUS_OBJECT_NAME_INVALID` 下载失败，并通过后台懒探测 100% 向下兼容历史 201–216 字节旧目录
- **SMB 阅读提速**：新增画廊目录清单 5 分钟内存缓存（含长标题父目录支持）、128 MiB 本地磁盘 LRU 原子缓存、3 线程并发优先级顺序预加载（最高 20 页，跟随下载设置中的预加载页数，本地缓存命中零打断、前台未命中自动让路）、64 KiB 流缓冲与 SMBJ 1 MiB 读写缓冲
- **修复**：`FILE_PROVIDER_AUTHORITY` 与 `com.ehviewer.smb[.debug].fileprovider` 对齐

### v2.2 (基于上游 2.0.1.8)

- **修复**：SMB 多线程并发下载闪退（`SMBRuntimeException` 转 `IOException`，`connectFast` 超时提升至 15s / 30s）
- **UI 打磨**：SMB 服务器列表卡片化、目录选择器仅显示文件夹、图标主题化适配
- **更新检测与关于页**：更新源指向本仓库 `feedauthor/update.json`，精简关于页并移除捐赠功能

### v2.1 (基于上游 2.0.1.8)

- **多服务器支持**：配置多个 SMB 服务器，支持故障自动/手动切换
- **快速健康检测**：2 秒超时检测服务器可达性，启动时弹出 ProgressDialog 防止误操作
- **自动切换开关**：设置中可开启/关闭自动切换
- **中文 UI**：完整中文翻译
- **并发安全优化**：服务器切换时延迟清理旧连接，避免中断进行中的读取

### v2.0 (基于上游 2.0.1.8)

- 添加 SMB 远程存储支持
- 添加 SMB 连接管理器（超时、重试、全局连接复用）
- 添加 SMB 文件浏览器（连接测试、目录导航、新建文件夹）
- 添加 EncryptedSharedPreferences 密码加密存储
- 支持切换本地/SMB 存储模式与从 SMB 读取已下载画廊

---

## Thanks

感谢 Ehviewer 奠基人 [Hippo/seven332](https://github.com/seven332)  
感谢 [xiaojieonly/Ehviewer_CN_SXJ](https://github.com/xiaojieonly/Ehviewer_CN_SXJ) 的持续维护

本项目基于以下开源库构建：
- [SmbJ](https://github.com/hierynomus/smbj) — SMB 协议纯 Java 实现
- [AOSP](http://source.android.com/)
- [okhttp](https://github.com/square/okhttp)
- [greenDAO](https://github.com/greenrobot/greenDAO)
- 以及原版使用的所有开源库
