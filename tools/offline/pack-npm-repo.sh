#!/usr/bin/env bash
#
# 把 npm 依赖缓存（离线包里的 npm-cache）打包成 zip（Linux/macOS）。
#
# 为什么打包 npm 缓存而不是 node_modules：离线机器需要的是 npm 能"离线安装"的
# 缓存目录（npm ci --offline 使用）；node_modules 与平台/架构绑定，且没有索引，
# 换机器不可靠。
#
# 用法：
#   ./pack-npm-repo.sh [源目录] [输出 zip] [--force]
# 默认：
#   源目录   <仓库根>/offline/npm-cache
#   输出     <仓库根>/offline/dist/slackerdb-<version>-npm-cache.zip
#
# 解包：
#   unzip slackerdb-0.2.2-npm-cache.zip -d /opt/offline/npm-cache
# 使用：
#   export NPM_CONFIG_CACHE=/opt/offline/npm-cache
#   export NPM_CONFIG_OFFLINE=true
#   mvn -o -Pdbdesk -pl dbdesk -am -DskipTests package
#
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
VERSION="$(sed -n 's:.*<version>\(.*\)</version>.*:\1:p' "$REPO_ROOT/pom.xml" | head -n 1)"
[ -n "$VERSION" ] || VERSION="unknown"

SOURCE="${1:-$REPO_ROOT/offline/npm-cache}"
OUTPUT="${2:-$REPO_ROOT/offline/dist/slackerdb-$VERSION-npm-cache.zip}"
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

echo "打包 npm 缓存: $SOURCE"
echo "          -> $OUTPUT"
start="$(date +%s)"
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
