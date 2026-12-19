# 九号固件抓取（Xposed 模块）

一个 LSPosed 模块：hook 九号出行 App 的网络层，自动捕获服务器下发的固件签名直链并下载到手机。

**只负责下载，不做任何解密。** 九号下发的固件本身就是加密包，设备收到后自己解密。

---

## 一、它在做什么

九号的固件下载地址形如：

```
https://ota-bj.ninebot.com/blueEncrypt/TFT/Z019CYX24MHCA179/81772/0/1/0156.bin?X-Amz-...
```

这是 **AWS SigV4 签名直链，24 小时有效**，由服务器在你打开 App 固件页时实时签发。签名覆盖完整路径，不能改字段复用、不能续期。

模块做的事情：

1. hook `okhttp3.internal.http.RealInterceptorChain.proceed`
2. 遍历每个请求，读 URL
3. 命中 `/blueEncrypt/` 就说明这是固件直链
4. 后台线程用 `HttpURLConnection` 下载
5. 校验 `Content-Length`，落盘到九号 App 的外部私有目录

---

## 二、产物在哪

```
/sdcard/Android/data/cn.ninebot.ninebot/files/fw/
├── TFT_0156.bin      固件本体
├── DIS_xxxx.bin      其它部件（如果有）
├── manifest.txt      下载记录（时间 / 文件名 / 大小）
└── hook.log          运行日志（排查问题看这个）
```

这个路径不需要额外存储权限，文件管理器能直接看到。也可以这样导出到电脑：

```powershell
adb pull /sdcard/Android/data/cn.ninebot.ninebot/files/fw ./fw
```

---

## 三、在 GitHub 上编译（不需要本地 Android SDK）

### 1. 建仓库

在 GitHub 新建一个空仓库，把本目录下所有文件传上去。

用命令行的话：

```bash
cd nb-fw-grabber
git init
git add .
git commit -m "init"
git branch -M main
git remote add origin https://github.com/<你的用户名>/nb-fw-grabber.git
git push -u origin main
```

### 2. 等 Actions 跑完

推送后会自动触发 `.github/workflows/build.yml`：

- 装 JDK 17
- 装 Android SDK
- 下载 Xposed API（`api-82.jar`，先试官方源，失败自动换 GitHub 镜像）
- 把 `compileOnly` 依赖改成本地 jar
- `gradle :app:assembleRelease`
- 上传产物

也可以在仓库页面 **Actions → Build Xposed Module → Run workflow** 手动触发。

### 3. 下载 APK

Actions 跑完后，进那次运行页面，底部 **Artifacts** 里下载 `nb-fw-grabber-apk`，解压得到 `nb-fw-grabber.apk`。

---

## 四、手机上怎么用

### 前提

- 手机已 root
- 装了 **LSPosed**（Zygisk 版）
- 装了 **九号出行**（`cn.ninebot.ninebot`）

> 你现在的手机是 **APatch**（`u:r:magisk:s0`），要跑 LSPosed 需要先装 **Zygisk Next**，再用它加载 LSPosed。装完重启一次。

### 步骤

1. 安装 `nb-fw-grabber.apk`
2. 打开 **LSPosed 管理器** → 模块 → 启用「九号固件抓取」
3. **作用域勾选** `九号出行`（`cn.ninebot.ninebot`）
4. 强制停止九号出行，再重新打开
5. 进入**这辆车的固件升级页**，停留 10 秒（不用点升级）
6. 去文件管理器看 `Android/data/cn.ninebot.ninebot/files/fw/`

模块日志同时写在 `hook.log`，也可以用 LSPosed 管理器里的「日志」页看。

---

## 五、排查

| 现象 | 看哪里 |
|---|---|
| `fw` 目录没生成 | LSPosed 里模块没启用，或作用域没勾九号 App |
| `hook.log` 里没有 `hook okhttped` | 九号 App 版本换了 OkHttp 实现，需要调整 hook 点 |
| `hook.log` 有 `capture` 但没 `saved` | 直链已过期（`http 403`）或网络问题 |
| 有 `saved` 但文件很小 | 下载被中断，删掉 `.part` 重试 |

常见日志：

```
module loaded; out=/storage/emulated/0/Android/data/cn.ninebot.ninebot/files/fw
okhttp hooked
capture https://ota-bj.ninebot.com/blueEncrypt/TFT/.../0156.bin?X-Amz-...
saved TFT_0156.bin 1791552 bytes
```

---

## 六、说明

- 模块只读取请求 URL，不修改、不阻断、不注入任何请求内容
- 不收集、不上传任何数据，所有文件只在手机本地
- 固件是**加密包**，这是九号的正常下发形式，设备侧自行解密；本项目不做解密
- 直链 24 小时内有效，过期需要重新进 App 固件页触发一次

## v3（2026-12-19）适配九号新版壳 dex

九号出行 App 2026-12 之后的版本把 `classes.dex` 拆成「小壳 dex + 尾部大载荷」，
okhttp 类由子 ClassLoader 运行时加载，v2 的 `findClass("okhttp3.Request")` 必定抛
`ClassNotFoundException`，hook 从未装上。

v3 改为 hook `ClassLoader.loadClass(String)`，`okhttp3.Request` /
`Request$Builder` 一落地就挂 `url()` 旁观 hook，另加 `java.net.URL` 构造器兜底。
全程只读，不拦截调用链。
