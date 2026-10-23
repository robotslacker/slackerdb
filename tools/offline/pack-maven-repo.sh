#!/usr/bin/env bash
#
# 把 Maven 本地仓库目录打包成 zip（Linux/macOS）。
#
# 为什么需要脚本：Maven 没有"导出整个本地仓库"的目标（deploy 是上传单个构件，
# install 是写本地仓库）。离线包因此用脚本打包。
#
# 用法：
#   ./pack-maven-repo.sh [源目录] [输出 zip] [--force]
# 默认：
#   源目录   <仓库根>/offline/m2
#   输出     <仓库根>/offline/dist/slackerdb-<version>-m2.zip
#
# 解包：
#   unzip slackerdb-0.2.2-m2.zip -d /opt/offline/m2
# 使用：
#   mvn -o -Dmaven.repo.local=/opt/offline/m2 -DskipTests package
#
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
VERSION="$(sed -n 's:.*<version>\(.*\)</version>.*:\1:p' "$REPO_ROOT/pom.xml" | head -n 1)"
[ -n "$VERSION" ] || VERSION="unknown"

SOURCE="${1:-$REPO_ROOT/offline/m2}"
OUTPUT="${2:-$REPO_ROOT/offline/dist/slackerdb-$VERSION-m2.zip}"
FORCE="${3:-}"

if [ ! -d "$SOURCE" ]; then
    echo "源目录不存在: $SOURCE（先运行 mvn -Poffline-bundle validate 生成）" >&2
    exit 1
fi

file_count="$(find "$SOURCE" -type f | wc -l | tr -d ' ')"
if [ "$file_count" -eq 0 ]; then
    echo "源目录是空的: $SOURCE" >&2
    exit 1
fi

if [ -e "$OUTPUT" ] && [ "$FORCE" != "--force" ] && [ "$FORCE" != "-f" ]; then
    echo "目标已存在: $OUTPUT（加 --force 覆盖）" >&2
    exit 1
fi

if ! command -v jar >/dev/null 2>&1; then
    echo "需要 JDK 自带的 jar 命令（把 JDK 21 的 bin 放进 PATH）" >&2
    exit 1
fi

mkdir -p "$(dirname "$OUTPUT")"
rm -f "$OUTPUT"

echo "打包 Maven 仓库: $SOURCE"
echo "            -> $OUTPUT"
start="$(date +%s)"
# jar 创建标准 zip（支持 Zip64）；--no-manifest 避免多出 META-INF。
jar --create --file "$OUTPUT" --no-manifest -C "$SOURCE" .
end="$(date +%s)"

entries="$(jar --list --file "$OUTPUT" | wc -l | tr -d ' ')"
size_mb="$(( $(wc -c < "$OUTPUT") / 1024 / 1024 ))"
if command -v sha256sum >/dev/null 2>&1; then
    sha="$(sha256sum "$OUTPUT" | cut -d' ' -f1)"
else
    sha="$(shasum -a 256 "$OUTPUT" | cut -d' ' -f1)"
fi

echo "完成: 源文件 $file_count 个，zip 条目 $entries 个，${size_mb} MB，用时 $((end - start))s"
echo "SHA256: $sha"
