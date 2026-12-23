#!/usr/bin/env bash
# Installs the Homebrew formula from freshly built bundles and starts the server from it.
# Usage: check.sh <folder with the bundles and safer-sql-mcp.rb>
set -euo pipefail

dist="$(cd "$1" && pwd)"
out="$(mktemp -d)"
export HOMEBREW_NO_AUTO_UPDATE=1 HOMEBREW_NO_INSTALL_CLEANUP=1

brew tap-new --no-git local/test
brew trust local/test
sed "s|https://github.com/[^\"]*/releases/download/v[^/\"]*|file://$dist|" "$dist/safer-sql-mcp.rb" \
  > "$(brew --repository local/test)/Formula/safer-sql-mcp.rb"
deps="$(brew deps local/test/safer-sql-mcp)"
if [ -n "$deps" ]; then
  echo "::error::The formula has dependencies: $deps"
  exit 1
fi
brew install local/test/safer-sql-mcp
brew test local/test/safer-sql-mcp
launcher="$(brew --prefix)/bin/safer-sql-mcp"
grep -q "SAFER_SQL_MCP_LAUNCHER=\"$launcher\"" "$launcher"

# It answers an MCP client. A client keeps the pipe open while it waits for answers, so this does too.
{
  printf '%s\n' \
    '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"smoke","version":"1"}}}' \
    '{"jsonrpc":"2.0","method":"notifications/initialized"}' \
    '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'
  sleep 5
} | "$launcher" --config "$out/config.yaml" > "$out/stdio.out"
grep -q '"name":"list_connections"' "$out/stdio.out"
