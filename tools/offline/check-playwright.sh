#!/usr/bin/env bash
#
# 检查离线环境下 UI 测试（Playwright）的前置条件（Linux/macOS）。
#
# 需要三样东西：
#   1) Maven 仓库里的 Playwright Java 构件（playwright + driver-bundle）；
#      driver-bundle 约 205 MB，内含各平台 Node，所以不需要系统 Node；
#   2) 一个 Chromium 内核浏览器：Windows 默认 Edge；Linux 用 chrome/chromium，
#      并通过 -Ddbdesk.ui.edge=<路径> 告诉测试；
#   3) PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1，避免 Playwright 去 cdn.playwright.dev
#      下载约 180 MB 的浏览器。
#
# 用法：
#   ./check-playwright.sh [M2 目录] [浏览器路径]
# 退出码：0 = 可以跑 UI 测试；1 = 有缺项。
#
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [ -d "$SCRIPT_DIR/m2" ] || [ -d "$SCRIPT_DIR/dist" ] || [ -f "$SCRIPT_DIR/MANIFEST.txt" ]; then
    BUNDLE_ROOT="$SCRIPT_DIR"
else
    BUNDLE_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)/offline"
fi

M2="${1:-$BUNDLE_ROOT/m2}"
BROWSER="${2:-}"

echo "== Playwright 离线自检 =="
echo "Maven 仓库: $M2"

# 交付形态可能只保留 zip：先提示解包，而不是只报"缺 jar"。
# 空目录同样视为未解包（Maven 在 offline 失败时会留下空 m2/）。
M2_FILES="$(find "$M2" -type f 2>/dev/null | wc -l | tr -d ' ' || echo 0)"
if [ "$M2_FILES" -eq 0 ]; then
    M2_ZIP="$(find "$BUNDLE_ROOT/dist" -maxdepth 1 -name '*-m2.zip' 2>/dev/null | head -n 1 || true)"
    if [ -n "$M2_ZIP" ]; then
        echo "  [未解包] Maven 仓库 zip: $M2_ZIP"
        echo "  先解包再自检："
        echo "    unzip \"$M2_ZIP\" -d <目标>/m2"
        echo "    ./check-playwright.sh <目标>/m2"
    else
        echo "  [缺失] Maven 仓库不存在: $M2"
    fi
    exit 1
fi

ok=1
problems=()

PLAYWRIGHT_JAR="$(find "$M2/com/microsoft/playwright/playwright" -name 'playwright-*.jar' \
    ! -name '*sources*' ! -name '*javadoc*' 2>/dev/null | sort | tail -n 1 || true)"
DRIVER_JAR="$(find "$M2/com/microsoft/playwright/driver-bundle" -name 'driver-bundle-*.jar' \
    ! -name '*sources*' ! -name '*javadoc*' 2>/dev/null | sort | tail -n 1 || true)"

if [ -n "$PLAYWRIGHT_JAR" ]; then
    echo "  [OK]   playwright      $(basename "$PLAYWRIGHT_JAR") ($(du -k "$PLAYWRIGHT_JAR" | cut -f1) KB)"
else
    echo "  [缺失] playwright（com.microsoft.playwright:playwright）"
    problems+=("Maven 仓库缺少 playwright jar")
    ok=0
fi

if [ -n "$DRIVER_JAR" ]; then
    echo "  [OK]   driver-bundle   $(basename "$DRIVER_JAR") ($(( $(wc -c < "$DRIVER_JAR") / 1024 / 1024 )) MB，内含各平台 Node)"
else
    echo "  [缺失] driver-bundle（com.microsoft.playwright:driver-bundle）"
    problems+=("Maven 仓库缺少 driver-bundle jar")
    ok=0
fi

if [ -z "$BROWSER" ]; then
    for candidate in \
        "/c/Program Files (x86)/Microsoft/Edge/Application/msedge.exe" \
        "/c/Program Files/Microsoft/Edge/Application/msedge.exe" \
        "$(command -v google-chrome || true)" \
        "$(command -v chromium || true)" \
        "$(command -v chromium-browser || true)" \
        "$(command -v microsoft-edge || true)"; do
        if [ -n "$candidate" ] && [ -e "$candidate" ]; then
            BROWSER="$candidate"
            break
        fi
    done
fi

if [ -z "$BROWSER" ]; then
    # 离线包自带的 Chrome for Testing（browsers/ 解包后）
    VENDORED="$(find "$BUNDLE_ROOT/browsers" -type f \( -name chrome -o -name chrome.exe \) 2>/dev/null | head -n 1 || true)"
    if [ -n "$VENDORED" ]; then
        BROWSER="$VENDORED"
    fi
fi

if [ -n "$BROWSER" ] && [ -e "$BROWSER" ]; then
    echo "  [OK]   浏览器         $BROWSER"
    case "$BROWSER" in
        "/c/Program Files (x86)/Microsoft/Edge/Application/msedge.exe"|"/c/Program Files/Microsoft/Edge/Application/msedge.exe"|*google-chrome*|*chromium*) ;;
        *) echo "        提示：运行时用 -Ddbdesk.ui.edge=$BROWSER 显式指定。" ;;
    esac
else
    BROWSER_ZIPS="$(find "$BUNDLE_ROOT/browsers" -maxdepth 1 -name '*.zip' 2>/dev/null | head -n 5 || true)"
    if [ -n "$BROWSER_ZIPS" ]; then
        echo "  [未解包] browsers/:"
        for z in $BROWSER_ZIPS; do echo "          $(basename "$z")"; done
        echo "        先按 browsers/README.txt 解包，再用 -Ddbdesk.ui.edge=<解包后的 chrome> 运行。"
        problems+=("browsers/ 里的浏览器尚未解包")
    else
        echo "  [缺失] 浏览器（Edge / Chrome / Chromium）"
        echo "        装一个 Chromium 内核浏览器，并用 -Ddbdesk.ui.edge=<路径> 指定。"
        problems+=("找不到 Chromium 内核浏览器")
    fi
    ok=0
fi

if [ "${PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD:-}" = "1" ]; then
    echo "  [OK]   PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1"
else
    echo "  [提示] PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=${PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD:-<未设置>}（测试代码会自己设；建议 CI 里也设成 1）"
fi

echo
if [ "$ok" -eq 1 ]; then
    echo "结论：可以运行 UI 测试。"
    echo "  1) 启动服务端与控制台："
    echo "       java -jar dbdesk/target/slackerdb-dbdesk-0.2.2.jar"
    echo "  2) 跑 UI 用例（默认跳过，必须给 dbdesk.ui.url）："
    echo "       mvn -Pdbdesk -pl dbdesk test \"-Ddbdesk.ui.url=http://127.0.0.1:8090/\" \\"
    echo "         \"-Ddbdesk.ui.edge=$BROWSER\""
else
    echo "结论：缺少 UI 测试所需内容，见上面的 [缺失] 项。"
    for problem in "${problems[@]}"; do echo "  - $problem"; done
    exit 1
fi
