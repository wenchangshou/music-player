# 听音室 · QNAP 安装

已有 Home 容器的用户请先看[后台检查、验签和一键升级](UPDATES.md)。首次切换到带升级程序的基础镜像后，兼容的应用更新可直接在管理后台安装。

TS-551 选 listening-room-amd64.tar。ARM 64 位机型选 listening-room-arm64.tar。每台机器只导入一个文件。

1. 在 File Station 建立 Container/listening-room/data 专用目录，确认实际音乐共享文件夹的位置。
2. 在 Container Station 的「映像」页面导入 tar，选中 listening-room:qnap-amd64 创建容器。ARM 机型对应 qnap-arm64。
3. 使用 NAT 或桥接端口映射，将 NAS 的 TCP 8880 映射到容器 TCP 8880。若端口已占用，可把 NAS 端改为 18880。保留镜像默认启动命令，无需特权模式。
4. 添加两个主机目录挂载。将新建的 data 目录读写挂载至 /data，音乐目录只读挂载至 /music。设置自动重启。
5. 在可信局域网访问 http://NAS-IP:8880/admin/ 初始化管理员。添加「服务器本地目录」音源，路径填 /music，保存并扫描。播放器位于 http://NAS-IP:8880/ 。首次初始化前请勿开放公网访问。

也可在导入映像后通过「应用程序」使用 compose.yaml 创建。先将示例中的 /share/Music 和 /share/Container/listening-room/data 改为 NAS 上的实际路径。ARM 机型还需替换映像标签。

镜像不含个人数据库、音乐、在线服务凭据。/data 存放数据库和服务数据，升级前停机备份，重建容器时重新挂载。只读音乐目录无法写回歌词、整理或下载文件。需要在线服务配置时，可将配置文件只读挂载至 /config/config.json 并设置环境变量 TIDAL_RELAY_CONFIG=/config/config.json。

## 从源码重建

在项目根目录使用支持双架构的 Buildx 构建器，跨架构执行需要 QEMU 或对应架构的构建节点。以下命令分别导出 Docker 归档。

```sh
for arch in amd64 arm64; do
  docker buildx build --platform "linux/$arch" -f deploy/qnap/Dockerfile \
    --provenance=false -t "listening-room:qnap-$arch" --load .
  docker save "listening-room:qnap-$arch" | gzip -9 > "listening-room-$arch.tar.gz"
done
```
