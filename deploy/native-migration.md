# 原生安卓与 PostgreSQL 迁移

原生候选包从 Gradle 构建。切换期间，旧版 Android、Web 和 iOS 继续使用原有接口，Go 和 Python 共用同一个 PostgreSQL 数据库和媒体目录。

## 构建候选包

在项目根目录打开终端。构建需要 JDK 17 和 Android SDK 35。Windows 运行 `mobile\android-native\gradlew.bat -p mobile\android-native :app:assembleDebug`。调试包的应用 ID 为 `campus.cats.debug`，可以与正式版并存。APK 输出到 `mobile/android-native/app/build/outputs/apk/debug/`。

GitHub Actions 的 **Native Android candidate** 支持手动用正式密钥签名并校验升级候选包。APK 保存在工作流产物中。原生高德底图使用绑定 `campus.cats` 与正式证书 SHA-1 的 Android Key，对应构建变量 `CAMPUS_ANDROID_AMAP_KEY`。

## 演练共享数据迁移

准备独立的 PostgreSQL 数据库和受保护的 SQLite 快照。常规归档会删去会话、限流记录和 Agent 配置，迁移需要包含这些数据的完整快照。另行保管原 `agent-key.fernet` 和媒体目录。迁移账户需要在目标库创建表、索引和触发器。

将 `CAMPUS_DATABASE_URL` 指向演练库后，从项目根目录运行以下命令。

```bash
python -m pip install -r server/requirements.txt
python -B server/migrate_postgres.py --init
python -B server/migrate_postgres.py --sqlite /secure/campus.snapshot.sqlite3
python -B server/migrate_postgres.py --sqlite /secure/campus.snapshot.sqlite3 --apply
```

审阅试导入输出后再执行带 `--apply` 的命令。核对档案、目击、图片、在途投票、序列及加密配置，重复导入同一快照验证幂等。先用指向演练库的 Python API 检查旧 APK 和 Web 的读写。

## 启动 Go 与视觉服务

沿用校区、Web 地图和视觉模型配置。Go 和 Python 进程共用 `CAMPUS_DATABASE_URL`、`CAMPUS_DATA_DIR` 和 `CAMPUS_MEDIA_DIR`。将 `CAMPUS_VISION_KEY` 设为至少 32 字节的随机字符串，将 `CAMPUS_VISION_URL` 和 `CAMPUS_COMPAT_URL` 指向本机的 Python 服务，例如 `http://127.0.0.1:8765`。用 `CAMPUS_GO_BIND` 设置 Go 的监听地址。单机使用 `127.0.0.1:8766`，双机使用仅入口机可达的私网地址。

```bash
mkdir -p bin
(cd backend && go build -o ../bin/campuscats .)
gunicorn --chdir server --workers 1 --threads 8 --timeout 90 \
  --bind 127.0.0.1:8765 'vision_service:create_gateway_app()'
```

在另一终端加载同样的环境并运行 `bin/campuscats`。本机 `GET /healthz` 应返回 `{"ok":true}`。Go 直接处理核心业务，过渡版 Python 提供兼容接口并复用进程内的视觉模型。识别接口受内网地址和令牌约束。

使用 systemd 时，参考同目录的 Go、Python 和 Go 版结算服务示例。Nginx 把 `/api/` 与 `/media/` 转发给业务服务，网页与下载仍由原站点提供。沿用现有的一分钟定时器，并在切换结算服务前停止旧的定时结算。

## 正式切换与恢复

1. 暂停正式库写入和结算，等待在途请求结束。用 SQLite 的备份接口生成一致快照，并将快照和密钥分别保存在受限目录。
2. 导入 PostgreSQL，抽查已有登录态、在途投票、命名权和原图访问。先由过渡版 Python API 恢复业务，再安排 Go 流量切换。分别核对错误率、识别耗时和数据库连接数。
3. 开放写入前可以把流量接回 SQLite。PostgreSQL 写入新数据后，服务回退到同一个 PostgreSQL 上的 Python API 和对应结算服务。若需要回退数据库，先对齐新增记录。
4. 在已有正式 0.6.8 的测试设备上验证旧版、原生版和下一候选版连续覆盖升级，核对旧草稿与应用内更新，再同步发布 APK 和版本元数据。
