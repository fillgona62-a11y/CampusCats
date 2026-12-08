# 在学校部署琴园有猫

业务机运行 Go API、PostgreSQL 和 Python 模型服务。Nginx 提供 HTTPS 入口、静态素材、APK 下载和鉴权后的图片分发。网页入口和脚本由 Go 使用内容摘要校验缓存。Android、iOS 和 Web 通过同一个公网域名使用共享图鉴。已有 SQLite 数据请先按迁移指南演练。[旧数据迁移](native-migration.md#迁移现有数据库)

## 在业务机启动

准备 Go 1.26、Python 3.10 或更新版本、PostgreSQL 15 或更新版本、带 HTTP/2 模块的 Nginx 1.25.1 或更新版本，以及 systemd。以下示例使用本机 PostgreSQL Unix 套接字，服务账号和数据库角色均为 `campuscats`。先创建 Linux 服务账号，再为该账号创建 PostgreSQL 角色及其拥有的空库。

```bash
sudo -u postgres createuser campuscats
sudo -u postgres createdb --owner=campuscats campuscats
```

将发布代码放在 `/srv/campuscats/current`。从该目录编译 Go，并安装 Python 依赖。部署用户需预先具有发布目录与虚拟环境目录的写权限。

```bash
mkdir -p bin
(cd backend && go build -o ../bin/campuscats .)
python3 -m venv /srv/campuscats/vision-venv
/srv/campuscats/vision-venv/bin/python -m pip install -r server/requirements.txt
sudo install -d -o campuscats -g campuscats -m 0750 /var/lib/campuscats /srv/campuscats-media
```

将 `env.example` 复制到 `/etc/campuscats.env` 并限制其读权限。填入 `CAMPUS_VISION_KEY`，该值可用 `openssl rand -hex 32` 生成。Go 和 Python 读取同一份配置。按需在同一文件设置原有模型路径和云端视觉配置。

```bash
for unit in campuscats-db.service campuscats-go.service campuscats-python.service \
  campuscats-community-go.service campuscats-community-go.timer; do
  sudo install -m 0644 "deploy/$unit.example" "/etc/systemd/system/$unit"
done
sudo systemctl daemon-reload
sudo systemctl enable --now campuscats-go.service campuscats-community-go.timer
curl --fail http://127.0.0.1:8766/healthz
```

Go 的健康检查正常时返回 `{"ok":true}`。Python 内部服务仅监听业务机回环地址。然后安装公用响应头片段，按 `nginx.conf.example` 配置域名、证书与媒体目录读取权限。

```bash
sudo install -D -m 0644 deploy/nginx-response-headers.conf.example \
  /etc/nginx/snippets/campuscats-response-headers.conf
sudo nginx -t
sudo systemctl reload nginx
```

新部署的 Go 服务默认给会话 Cookie 加上 `Secure`，HTTPS 入口也会为转发的会话 Cookie 补上该属性。既有站点可核对 `/etc/campuscats.env` 中的 `CAMPUS_SECURE_COOKIE=1`。本地 HTTP 开发继续通过原启动脚本运行。

在手机上用 HTTPS 验证游客浏览、登录、联合查图和图片访问。检查下载元数据的 `Content-Type` 为 `application/json`。访问 `/app.js` 并携带首次返回的 `ETag` 再次请求，内容一致时应返回 `304`。通过支持 HTTP/2 的客户端检查连接已协商 `h2`，压缩响应应包含 `Vary: Accept-Encoding`。调整内容安全策略时，先在测试站点确认上传、地图资源、定位权限和 PWA 加载。

## 更新现有站点

0.7.3 首次部署时，切换到包含本次更新的目录后，在启动新版 Go API 和 Python 模型服务前重跑数据库初始化。此操作添加可空的照片定位字段，旧照片继续沿用原有的区域和坐标。

```bash
sudo systemctl restart campuscats-db.service
sudo systemctl restart campuscats-python.service campuscats-go.service
```

已有 Web 高德配置继续使用。正式签名构建从 GitHub Actions Secret `CAMPUS_ANDROID_AMAP_KEY` 读取 Android Key。先用签名测试包验证地图和定位，再走正式发布流程。

更新 Nginx 时一并安装公用响应头片段。启用高德代理的站点也应核对私有代理配置中的引用，更新时使用站点原有的高德安全密钥。

## 准备官网下载包

采用 GitHub Release 分发的版本，在切换 `current` 前，对待上线的发布目录运行以下命令。脚本按该目录的版本元数据选择对应 Release，下载 APK，校验 SHA-256 后才写入 `downloads/`。校验失败时保留当前站点，待下载问题处理后再切换。

```bash
python3 deploy/fetch-android-apk.py /srv/campuscats/releases/incoming
```

Nginx 和版本接口读取同一次部署的 `downloads/`。官网链接继续使用 `/downloads/CampusCats-Android.apk`。发布后从站点下载一次文件，对照 `/api/app/version` 返回的版本、签名指纹和下载地址中的 SHA-256。[发布与验证安卓更新](native-migration.md#发布与验证安卓更新)

已有站点可继续分发当前已部署的 0.7.2。若要把 0.7.2 本身也迁到 Release，先在 `v0.7.2` 附上原始签名 APK，确保其 SHA-256 与该版本的元数据一致。

## 地图与双机部署

Web 端高德 Key 在高德控制台绑定公网域名。按 `amap-nginx.conf.example` 配置 Nginx 私有代理文件，将安全密钥放在该文件中。安卓底图需要单独申请 Android Key，与正式包名和签名 SHA-1 绑定。[安卓签名与构建](native-migration.md#构建安卓安装包)

浏览器会将 `/_AMapService/v3/log/init` 作为脚本加载。已确认该路径可能返回 JSONP 内容和 `application/octet-stream` 类型。示例只为带有效回调、成功返回的这类响应设置 JavaScript 类型。更新后在浏览器网络面板查验该请求，再分别检查底图、定位和地名解析。

使用第二台高带宽服务器时，把 Nginx 配置、完整的 `web/` 和校验后的下载目录发布到入口机。业务机不可达时，入口机可以用本地网页文件响应。入口机和业务机应使用同一份网页发布目录、APK 和版本元数据，再同步切换发布目录。将 `CAMPUS_GO_BIND` 指向业务机私网地址，用 `CAMPUS_TRUSTED_PROXIES` 填写入口机的私网 IP，并使业务端口仅入口机可达。图片目录可通过私网挂载给业务机写入，入口机读取。数据库和 Python 模型服务继续在业务机运行。排查图片加载慢时，在校园网和外部网络分别记录同一公开图片的首字节时间和总下载时间，并核对图片缓存头。

## 维护者与备份

新站可用环境文件里的 `CAMPUS_ADMIN_EMAIL` 与 `CAMPUS_ADMIN_PASSWORD` 初始化维护者。为已注册账号开通权限时，从发布目录以服务账号运行下面的命令，同时加载站点配置中的 PostgreSQL 连接和媒体路径。

```bash
/srv/campuscats/vision-venv/bin/python -B server/app.py --promote reviewer@example.edu
```

备份与恢复使用和数据库同一主版本的 `pg_dump` 与 `pg_restore`，并将对应的 PostgreSQL 客户端目录放在 `PATH` 前面。低写入时段执行 `save`，归档会保存数据库和它引用的照片，另行保管数据目录的 `agent-key.fernet`。恢复演练使用同主版本的空库、空媒体目录以及原加密密钥。

```bash
/srv/campuscats/vision-venv/bin/python -B server/backup_postgres.py save /srv/private-backups/campuscats.zip
```

为恢复进程设置隔离环境的 `CAMPUS_DATABASE_URL`、`CAMPUS_DATA_DIR` 和 `CAMPUS_MEDIA_DIR`，运行同一命令，将 `save` 换为 `restore`。启动隔离站点后核对账号、图片和在途投票。
