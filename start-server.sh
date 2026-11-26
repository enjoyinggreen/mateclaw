#!/usr/bin/env bash
set -euo pipefail

root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"

if [[ -f "$root/.env.local" ]]; then
  set -a
  # .env.local is a trusted shell configuration file.
  source "$root/.env.local"
  set +a
fi

if [[ -z "${JWT_SECRET:-}" ]]; then
  echo "JWT_SECRET is required in .env.local or the environment." >&2
  exit 1
fi

if [[ -z "${JAVA_HOME:-}" && -x /usr/libexec/java_home ]]; then
  export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
fi
if [[ -n "${JAVA_HOME:-}" ]]; then
  export PATH="$JAVA_HOME/bin:$PATH"
fi

case "${COPILOT_SDK_DEFAULT_CONNECTION:-inprocess}" in
  [iI][nN][pP][rR][oO][cC][eE][sS][sS])
    # In-process SDK loading interprets COPILOT_CLI_PATH as a native runtime location.
    unset COPILOT_CLI_PATH
    ;;
esac
export SPRING_DATASOURCE_URL="${SPRING_DATASOURCE_URL:-jdbc:h2:file:$root/mateclaw-server/data/mateclaw-fresh-20261123;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE}"
export SERVER_ADDRESS="${SERVER_ADDRESS:-127.0.0.1}"
export MATECLAW_COPILOT_DIAGNOSTICS_ENABLED="${MATECLAW_COPILOT_DIAGNOSTICS_ENABLED:-true}"
export MATECLAW_COPILOT_DIAGNOSTICS_RAW_ENABLED="${MATECLAW_COPILOT_DIAGNOSTICS_RAW_ENABLED:-false}"
export MATECLAW_COPILOT_DIAGNOSTICS_EXCHANGE_ENABLED="${MATECLAW_COPILOT_DIAGNOSTICS_EXCHANGE_ENABLED:-false}"

if [[ "$MATECLAW_COPILOT_DIAGNOSTICS_RAW_ENABLED" == "true" || "$MATECLAW_COPILOT_DIAGNOSTICS_EXCHANGE_ENABLED" == "true" ]]; then
  echo "Warning: raw Copilot diagnostics may contain credentials, cookies and conversation data." >&2
fi

cd "$root/mateclaw-server"
exec mvn spring-boot:run
