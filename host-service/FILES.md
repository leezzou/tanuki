# 豆芽 Host 项目文件

在电脑启动 Host 时选择文件权限。默认关闭，读权限允许浏览与分块下载，写权限允许在已授权项目中已有的文件夹内新建文件。协议不支持覆盖、创建目录、修改权限、运行文件、删除电脑文件，手机也不能改工作目录。

授权前请确认整个项目都适合分享。服务会排除隐藏项目项、已知账号及密钥文件名、常见凭据标记、Windows 设备名、特殊文件、符号链接和多重硬链接。项目目录链及文件归属会被重复核对。已知格式的检查无法识别任意源码、归档或普通文件里的秘密。使用普通系统用户和可信本机目录，与服务同权限的本机程序仍可能改动这些数据。

## 使用限制

- 单个文件最大 64 MiB，每块 1 到 65536 字节。路径用斜杠分隔，至多 24 层、1024 字节，单个名称至多 150 字节。每页默认 100 项、最多 200 项，单目录最多扫描 8192 项。
- 上传以确认偏移续传，建议连续采用 64 KiB 的块。同一文件最多 4096 块。单台设备同时预留 4 个文件、128 MiB，全主机 32 个文件、256 MiB。
- 暂存文件 24 小时无新块或建档满 7 天后失效，在服务启动或后续上传操作时清理。显式取消或撤销设备会清理对应的未完成内容。完成或失效的操作记录保留 7 天。设备和服务分别最多保留 256 和 2048 条上传记录，累计分块与操作回执达到 65536 条时停止接收新块。
- 项目与 Host 私有数据目录必须位于同一个支持硬链接的卷，手机才能新建上传。不能安全发布时返回 unsupported，读取仍按权限提供。服务禁止用可覆盖的重命名或直接写入目的文件充当回退。
- 未完成字节只写入服务私有目录 file-parts，权限由本机账号和文件系统保护，未作额外加密。files.sqlite 保存相对路径、归属、偏移和摘要。请勿公开这些文件。断开手机或重启服务不自动投递上传内容。

## 接口

信封使用 v1、相同 hostId 与操作 id，agentId、sessionId、taskId 为空字符串，seq 为 0。每次都要携带当前 workspaceId。所有 path 都相对已授权项目，根目录仅在列目录时用空字符串。

| 方法 | params 中 workspaceId 以外的字段 | result |
| --- | --- | --- |
| files.list | path，选填 limit、cursor | path、entries、nextCursor。每项含 name、directory、size 和 Unix 毫秒 modifiedAt。末页游标为空字符串 |
| files.read | path，选填 offset、limit、version | path、size、version、offset、nextOffset、eof、data。data 为标准 Base64，偏移按原始字节计。非零起点必带上次 version |
| files.upload.begin | path、size，可选 sha256 | 上传状态 |
| files.upload.status | uploadId | 上传状态 |
| files.upload.chunk | uploadId、offset、data | 上传状态 |
| files.upload.finish | uploadId | 上传状态 |
| files.upload.cancel | uploadId | cancelled 为 true |

上传状态包含 uploadId、path、size、offset、done 和 sha256。offset 为下一个可接收字节，sha256 为小写十六进制，未指定时在结束前为空字符串。相同建档操作号和参数可恢复记录。位置和字节均一致的块可以重传，已有文件或不相同的重复块会报 conflict。

服务先核对所有已接收分块和整文件摘要，再将提交意向持久化。使用 Node 自身的独立进程固定最终目录，仅在目录和临时文件身份均匹配时尝试一次不覆盖的硬链接。成功后清理私有临时别名。发布中途断线先用原上传标识查状态。处理中断后仅在原临时别名、目标、文件身份与完整摘要一致时确认成功。即使用户后来删除了文件，也不会重新发布。

收到 stale 时请刷新目录或重新选择文件，不应自动重建、改名或换主机。文件权限和上传记录都绑定原主机、设备、授权和项目。客户端只有在 done 为 true 时才能显示完成。

## 合成复测

在 host-service 目录运行以下命令。测试使用临时目录，额外启动的 Node 进程用于固定目录和模拟提交时退出。跨卷拒绝用合成卷编号验证。

~~~sh
node --check files.cjs
node --test --test-concurrency=1 test/files.test.cjs
~~~
