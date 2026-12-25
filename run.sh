#!/usr/bin/env bash
# ==========================================================
#  CliCoding 启动脚本 (Git Bash / WSL / macOS / Linux)
#
#  这些终端本身就是 UTF-8，不需要切换代码页，
#  直接调用 Maven 即可。
# ==========================================================
set -euo pipefail
cd "$(dirname "$0")"
# 优先跑 fat jar（mvn package 产出），免掉 Maven 启动与编译；
# 没打过包就退回 exec:java，保证 clone 下来直接能跑。
if [ -f target/clicoding.jar ]; then
    exec java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar target/clicoding.jar "$@"
fi
mvn -q -DskipTests package
exec java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar target/clicoding.jar "$@"
