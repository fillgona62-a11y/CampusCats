# 原生安卓与 PostgreSQL 迁移

安卓工程通过 Gradle 构建，新部署使用 Go 和 PostgreSQL。下面的步骤适用于仍运行旧 APK 或 SQLite 的站点。[新站部署](README.md)

## 构建安卓安装包

在项目根目录打开终端。构建需要 JDK 17 和 Android SDK 35。Windows 运行 `mobile\android\gradlew.bat -p mobile\android :app:assembleDebug`。调试包的应用 ID 为 `campus.cats.debug`，可以与正式版并存。APK 输出到 `mobile/android/app/build/outputs/apk/debug/`。自建站点可用 `-PcampusOrigin=https://cats.school.example` 配置地址。

GitHub Actions 的 **Android APK** 工作流在代码变更时构建调试包并运行测试。手动选择 `signed` 可用正式密钥构建覆盖升级候选包，产物保存在该次工作流中。原生高德底图使用绑定 `campus.cats` 与正式证书 SHA-1 的 Android Key，对应构建变量 `CAMPUS_ANDROID_AMAP_KEY`。

## 发布与验证安卓更新

1. 在待发布分支更新 `mobile/android/gradle.properties`，使 `campusVersionCode` 高于当前正式版。运行 **Android APK** 的 `prerelease` 模式，填写测试标识，例如 `1`。版本名为 `0.7.3` 时，测试标签为 `v0.7.3-test.1`。在 GitHub 的预发布页核对 APK 和 `android-release.json`。
2. 把测试 Release 的 `android-release.json` 用于独立 HTTPS 站点。从该版本源码的部署脚本拉取附件，将以下路径和标签替换为实际值。运行后核对 `/api/app/version` 返回的版本号比手机里已安装的正式包高，签名指纹与原正式包一致。

   ```bash
   python3 deploy/fetch-android-apk.py /srv/campuscats/releases/qa \
     --tag v0.7.3-test.1 --manifest /srv/campuscats/qa/android-release.json
   ```

3. 在装有旧正式包的测试设备上，把「我的 → 校园服务器」切到测试站点，进入「检查应用更新」。验证能下载、通过 App 内置的 SHA-256 与签名检查并覆盖安装。核对新版号和原有本机草稿，再用同一域名的官网下载链接确认可以下载相同的文件。
4. 测试完成后，从 `main` 运行 `publish`。工作流将签名包发布到对应正式 Release，只提交正式版元数据。按部署指南准备官网文件及版本接口。确认测试覆盖升级通过，且生产所用的正式元数据能从对应 Release 取得完全一致的 APK，再移除已经跟踪的旧 APK。

如果正式签名密钥只保存在本机，可在云端用 `unsigned` 模式构建，在本机签名后用 `release.py --verify-candidate` 检查升级候选包，加上 `--write-candidate-manifest` 导出 `android-release.json`。在 GitHub 为对应源码提交建立预发布，附件使用 `CampusCats-Android.apk` 和导出的元数据。正式发布时，用对应正式附件运行 `release.py --publish`，脚本会重新下载并核验附件，通过后才更新仓库里的版本元数据。两个命令都需要通过 `--build-tools` 指定 SDK Build Tools 路径。本机核验 Release 时，用 `--github-repository fillgona62-a11y/CampusCats` 指定仓库，并先登录 GitHub CLI。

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
4. 在已有正式 0.6.8 的测试设备上验证旧版、原生版和下一候选版连续覆盖升级，核对旧草稿与应用内更新。[安卓发布与升级验收](#发布与验证安卓更新)
