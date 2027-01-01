# 个人同步服务

一个实例对应一个个人视频库。Android 和 Windows 客户端使用相同的恢复密钥加密操作，VPS 保存按序排列的密文、设备列表及备份状态。独立的 Tato 来源授权在每个设备本地配置。

## 手机和电脑如何同步

打开「数据与同步」。版本号是服务器确认的操作序号，一条操作可以包含多个视频。

| 操作 | 结果 |
| --- | --- |
| 立即双向同步 | 先拉取本机缺少的操作，再上传本机积压。新设备用同一恢复密钥配对后会自动同步。 |
| 仅拉取更新 | 这次只下载，本机未上传的修改继续生效。后台自动同步仍会上传这些修改。 |
| 用服务器覆盖本机 | 适合放弃本机未上传的操作。先下载并验证完整目录，保存本机副本，再替换目录和观看状态。保留本机授权和设备偏好，清除旧扫描进度。 |
| 用本机覆盖服务器 | 管理员在服务器有尚未拉取的变更时可用。保留已同步的历史，用本机积压替换服务器上尚未拉取的部分。服务器会先留快照，其他设备要用服务器覆盖本机后才能继续同步。 |
| 请求服务器备份 | 保存服务器当前已有的内容。要包含手机的最新修改，先完成双向同步。 |

双方对同一视频分别收藏和续播，两项都保留。收藏和取消收藏按服务器确认顺序生效。重置后迟到的旧播放进度只进入历史。已合并的操作不能靠覆盖退回到过去，需要找之前的快照。强制覆盖要求来源非空，确认后若版本变化，请刷新再核对。旧版客户端需要升级才能识别切换后的同步世代。

## 新 VPS 和换机迁移（Ubuntu + systemd）

使用全新 Ubuntu 22.04 或 24.04 x86-64 VPS，带公网 IPv4。云防火墙和主机防火墙需允许 TCP 80、443，保留 SSH。脚本使用独立的 Nginx 站点和默认 HTTPS 监听，适用于这两个端口空闲的新机。已部署其他网站的机器可用下方 Docker 方式接入现有反向代理。

### 1. 在电脑准备安装包

在项目根目录打开 PowerShell。以下命令使用本机 Ubuntu WSL，编译依赖为 Rust stable、musl-tools 和 build-essential。将示例 IP 换成新机地址。

~~~powershell
$newIp = '203.0.113.10'
New-Item -ItemType Directory -Force .work | Out-Null
wsl -d Ubuntu -- sh -c '~/.cargo/bin/rustup target add x86_64-unknown-linux-musl'
wsl -d Ubuntu -- sh -c '~/.cargo/bin/cargo build --manifest-path server/Cargo.toml --locked --release --target x86_64-unknown-linux-musl --target-dir ~/tato-target'
wsl -d Ubuntu -- sh -c 'cp ~/tato-target/x86_64-unknown-linux-musl/release/tato-sync .work/tato-sync'
scp server/install-vps.sh .work/tato-sync "root@${newIp}:/root/"
~~~

### 2. 选择新建或迁移

**首次建库**，用下面的命令安装空库。已有库换机请直接执行后面的迁移步骤。

~~~powershell
ssh root@$newIp "sh /root/install-vps.sh $newIp"
~~~

**迁移已有库**，先让所有设备双向同步到相同版本，确认待上传为零，保存好原恢复密钥。下面的第一条 SSH 命令会停止旧服务并生成最终快照。仅在正式切换时执行。将旧地址换成自己的地址。

~~~powershell
$oldIp = '203.0.113.20'
ssh root@$oldIp 'systemctl stop tato-sync && runuser -u tato-sync -- /usr/local/bin/tato-sync --data /var/lib/tato-sync backup --full && ls -lt /var/lib/tato-sync/local'
~~~

选刚生成的小时快照，按实际文件名替换示例。若备份失败，先执行 `ssh root@$oldIp 'systemctl start tato-sync'` 恢复旧服务。

~~~powershell
scp "root@${oldIp}:/var/lib/tato-sync/local/20270101-23.sqlite" .work/migration.sqlite
scp .work/migration.sqlite "root@${newIp}:/root/migration.sqlite"
ssh root@$newIp "sh /root/install-vps.sh $newIp /root/migration.sqlite"
~~~

迁移保留目录、同步世代和操作序号，快照已剔除设备令牌和配对码。旧备份历史、GitHub 上传配置需单独迁移。只使用停服后最新快照做平移，旧恢复点按下方「恢复」流程处理。

### 3. 验证并配对

~~~powershell
ssh root@$newIp 'systemctl is-active tato-sync nginx tato-renew.timer'
curl.exe -i "https://$newIp/v1/status"
ssh root@$newIp 'runuser -u tato-sync -- /usr/local/bin/tato-sync --data /var/lib/tato-sync pair --admin'
~~~

三项服务均应返回 active，未带令牌的 HTTPS 请求应返回 401。手机断开旧配对，填写新地址、刚生成的配对码和原恢复密钥。其他设备分别生成普通配对码。核对目录版本、待上传数量、收藏和续播后，再停用旧机。切换期间仅允许一个实例接收写入。

### 4. 日常管理

安装脚本开启服务自启和 IP 证书自动续期。同步进程内置本地快照调度。以下命令在 VPS 上执行。

~~~sh
systemctl enable --now tato-sync tato-renew.timer
systemctl status tato-sync --no-pager
runuser -u tato-sync -- /usr/local/bin/tato-sync --data /var/lib/tato-sync backup --full
ls -lht /var/lib/tato-sync/local
journalctl -u tato-sync -n 30 --no-pager
~~~

## Docker 启动与配对

在此目录运行 Docker Compose，或使用 Rust 1.89 以上版本构建命令行程序。默认容器端口只映射到 VPS 本机。用自己的 HTTPS 反向代理将服务域名转发至 127.0.0.1:8732，允许请求体至少 5 MiB，避免记录授权头。手机填写服务根地址。

~~~sh
docker compose up -d --build
docker compose exec sync tato-sync pair --admin
~~~

配对码十分钟内可用一次。手机「我的 → 数据与同步」中填写地址、配对码，首个设备生成恢复密钥并离线保存。新增设备重新运行 `tato-sync pair`，输入同一恢复密钥。管理员设备具有撤销设备和请求备份的权限。恢复密钥、机器人令牌、GitHub 令牌均无需发给他人。

使用 systemd 部署时，若服务用户为 `tato-sync`、数据目录为 `/var/lib/tato-sync`，在 VPS 上用以下命令生成首台设备的配对码。后续普通设备去掉 `--admin`。

~~~sh
runuser -u tato-sync -- /usr/local/bin/tato-sync --data /var/lib/tato-sync pair --admin
~~~

## 异地备份

未配置备份公钥和 GitHub 时，「请求服务器备份」会立即创建 VPS 本地快照，完成数据库检查后更新同一小时的快照。页面显示北京时间。只配置 age 公钥时还会在 VPS 生成加密导出。配置私有仓库并成功发布后，页面才会显示已上传。

准备独立的私有仓库并先创建默认分支。使用 age-keygen 在可信设备生成备份密钥，私钥文件独立保存，VPS 只配置 age 公钥。设置以下环境变量后使用备份覆盖文件启动。

| 变量 | 内容 |
| --- | --- |
| TATO_BACKUP_RECIPIENT | age1 开头的公钥 |
| TATO_GITHUB_REPO | 私有仓库所有者和名称，例如 owner/private-library |
| TATO_GITHUB_TOKEN_FILE | 宿主机上专用于该私有仓库的令牌文件路径。仅允许服务账号读取。令牌需具有该仓库 Contents 读写权限 |

~~~sh
docker compose -f compose.yaml -f compose.backup.yaml up -d --build
docker compose exec sync tato-sync backup --full
~~~

服务每 15 分钟检查计划。每 6 小时保留本地一致性副本，最近 28 个。配置公钥后按北京时间每天 04:00 后生成加密恢复点，每周日和每月 1 日为全量。每日导出保存相对完整基线的累计目录增量及全部用户事件。每日保留 14 天、周备份 4 周、月备份 3 个月，保留点依赖的完整基线一并保留。

每次先验证仓库为私有，创建草稿并逐项核对上传摘要，然后发布。若上传中断，下一次尝试继续相同的草稿。仅清理带本地上传凭据记录且匹配指定标签的过期恢复点。开启远端之前先验证能在本地解密并恢复一个完整备份。

**目录恢复密钥按配置托管。** 配好 `TATO_BACKUP_RECIPIENT` 后，设备配对时会把目录恢复密钥用该 age 公钥加密，服务端只保存密文并写入备份清单；`restore` 用 age 私钥解密后，在新数据目录生成 `library.key`，用它即可配对新设备。服务端本身无法解开这份托管密文。若未配置备份公钥，旧备份不含目录恢复密钥；此时所有配对设备丢失后备份无法解密，请另行保存恢复密钥。托管意味着上传瞬间服务端内存中会出现明文密钥，请仅在自用服务端上启用。

## 恢复

从所选 Release 下载 manifest.json 和所有 .zst.age 分卷，放在以清单中 id 命名的文件夹内。如果 base 是另一个快照 ID，将其完整附件放在同一父目录下以该 ID 命名的文件夹中。下载和恢复使用有权读取该私有仓库的可信设备。

~~~sh
tato-sync --data ./restored restore --snapshot ./backups/SNAPSHOT_ID --identity ./recovery.agekey
~~~

目标目录必须全新。恢复会验证清单、密文、身份、基线、序号和完整记录数，成功后生成新的同步世代。保留原数据库和设备未提交的操作，核对后再切换服务。用原客户端恢复密钥和新配对码重新配对。在「数据与同步」中点「核对恢复点」，确认后客户端逐页比对两端共有的操作，保存本机副本，并将恢复点之后的本地事件重新排入同步队列。有冲突时保留原库供核对。

若备份包含托管密钥，恢复后的数据目录会生成 `library.key`（类 Unix 系统上仅属主可读）。在新设备配对时把它作为恢复密钥输入；不要通过聊天或云盘明文传递该文件。
