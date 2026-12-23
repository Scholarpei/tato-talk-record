# 个人同步服务

一个实例对应一个个人视频库。Android 和 Windows 客户端使用相同的恢复密钥加密操作，VPS 保存按序排列的密文、设备列表及备份状态。独立的 Tato 来源授权在每个设备本地配置。

## 启动与配对

在此目录运行 Docker Compose，或使用 Rust 1.89 以上版本构建命令行程序。默认容器端口只映射到 VPS 本机。用自己的 HTTPS 反向代理将服务域名转发至 127.0.0.1:8732，允许请求体至少 5 MiB，避免记录授权头。手机填写服务根地址。

~~~sh
docker compose up -d --build
docker compose exec sync tato-sync pair --admin
~~~

配对码十分钟内可用一次。手机「我的 → 数据与同步」中填写地址、配对码，首个设备生成恢复密钥并离线保存。新增设备重新运行 `tato-sync pair`，输入同一恢复密钥。管理员设备具有撤销设备和请求备份的权限。恢复密钥、机器人令牌、GitHub 令牌均无需发给他人。

## 异地备份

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

## 恢复

从所选 Release 下载 manifest.json 和所有 .zst.age 分卷，放在以清单中 id 命名的文件夹内。如果 base 是另一个快照 ID，将其完整附件放在同一父目录下以该 ID 命名的文件夹中。下载和恢复使用有权读取该私有仓库的可信设备。

~~~sh
tato-sync --data ./restored restore --snapshot ./backups/SNAPSHOT_ID --identity ./recovery.agekey
~~~

目标目录必须全新。恢复会验证清单、密文、身份、基线、序号和完整记录数，成功后生成新的同步世代。保留原数据库和设备未提交的操作，核对后再切换服务。新设备配对时需要原来的客户端恢复密钥。已绑定旧世代的本地库会阻止自动覆盖，需先处理本地积压及恢复对账。
