# 原生安卓与 PostgreSQL 迁移

安卓工程通过 Gradle 构建，新部署使用 Go 和 PostgreSQL。下面的步骤适用于仍运行旧 APK 或 SQLite 的站点。[新站部署](README.md)

## 构建安卓安装包

在项目根目录打开终端。构建需要 JDK 17 和 Android SDK 35。Windows 运行 `mobile\android\gradlew.bat -p mobile\android :app:assembleDebug`。调试包的应用 ID 为 `campus.cats.debug`，可以与正式版并存。APK 输出到 `mobile/android/app/build/outputs/apk/debug/`。自建站点可用 `-PcampusOrigin=https://cats.school.example` 配置地址。

GitHub Actions 的 **Android APK** 工作流在代码变更时构建调试包并运行测试。手动选择 `signed` 可用正式密钥构建覆盖升级候选包，产物保存在该次工作流中。原生高德底图使用绑定 `campus.cats` 与正式证书 SHA-1 的 Android Key，对应构建变量 `CAMPUS_ANDROID_AMAP_KEY`。

## 迁移现有数据库

准备独立的 PostgreSQL 数据库和受保护的 SQLite 快照。常规归档会删去会话、限流记录和 Agent 配置，迁移需要包含这些数据的完整快照。另行保管原 `agent-key.fernet` 和媒体目录。迁移账户需要在目标库创建表、索引和触发器。

将 `CAMPUS_DATABASE_URL` 指向演练库后，从项目根目录运行以下命令。

```bash
python -m pip install -r server/requirements.txt
python -B server/migrate_postgres.py --init
python -B server/migrate_postgres.py --sqlite /secure/campus.snapshot.sqlite3 --media-dir /srv/campuscats-media --agent-key-file /var/lib/campuscats/agent-key.fernet
python -B server/migrate_postgres.py --sqlite /secure/campus.snapshot.sqlite3 --media-dir /srv/campuscats-media --agent-key-file /var/lib/campuscats/agent-key.fernet --apply
```

审阅试导入输出后再执行带 `--apply` 的命令。核对档案、目击、图片、在途投票、序列及加密配置，重复导入同一快照验证幂等。先用指向演练库的 Python API 检查旧 APK 和 Web 的读写。

## 正式切换与恢复

1. 暂停正式库写入和结算，等待在途请求结束。用 SQLite 的备份接口生成一致快照，并将快照和密钥分别保存在受限目录。
2. 导入 PostgreSQL，在测试地址抽查登录态、在途投票、命名权、Agent 配置和原图访问。按部署指南让 Go 和 Python 模型服务使用同一数据库，切换到 Go API 和 Go 投票结算定时器。复查错误率、识别耗时和数据库连接数。
3. 开放写入前可以把流量接回 SQLite。PostgreSQL 写入新数据后，服务回退到同一个 PostgreSQL 上的 Python API 和对应结算服务。若需要回退数据库，先对齐新增记录。
4. 在已有正式 0.6.8 的测试设备上验证旧版、原生版和下一候选版连续覆盖升级，核对旧草稿与应用内更新。再用 **Android APK** 工作流的 `publish` 模式同步仓库 APK 和版本元数据，并随对应服务器发布更新官网下载。
