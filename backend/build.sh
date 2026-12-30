#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
if ! command -v mvn >/dev/null 2>&1; then
  echo "未找到 Maven。请先安装 Maven 3.8+，然后重新执行。" >&2
  exit 1
fi
# 默认跑测试；仅显式 SKIP_TESTS=1 时跳过（不推荐用于正式包）
if [ "${SKIP_TESTS:-0}" = "1" ]; then
  echo "警告：SKIP_TESTS=1，本次构建跳过测试。" >&2
  mvn -DskipTests clean package
else
  mvn clean package
fi
mkdir -p target/config
cp config/application.yml.example target/config/application.yml.example
cat > target/start.sh <<'EOS'
#!/usr/bin/env bash
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
CONFIG="$DIR/config/application.yml"
if [ ! -f "$CONFIG" ]; then
  echo "缺少配置文件 $CONFIG，请参照 config/application.yml.example 填写后重试。" >&2
  exit 1
fi
if grep -Eq '请填写实际密码|<内网|<Mongo|<MySQL|<[^>]*账号>' "$CONFIG"; then
  echo "配置文件 $CONFIG 仍含占位符，请填写真实连接信息后重试。" >&2
  exit 1
fi
exec java -jar "$DIR/patient-card-0.0.11-preview.9.jar" --spring.config.additional-location="file:$DIR/config/"
EOS
chmod +x target/start.sh
printf '\n构建完成。部署 target 目录，并将现有配置放入 target/config/application.yml：\n  %s\n' "$(pwd)/target"
