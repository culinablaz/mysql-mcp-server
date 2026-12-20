# Written by the release workflow of culinablaz/mysql-mcp-server from src/bundle/homebrew/mysql-mcp-server.rb
# in that repository. Change it there: an edit made here is overwritten by the next release.
class MysqlMcpServer < Formula
  desc "MCP server that gives AI agents guarded access to MySQL and MariaDB"
  homepage "https://github.com/culinablaz/mysql-mcp-server"
  version "@version@"
  license "Apache-2.0"

  # Each bundle carries its own Java runtime, so the formula depends on nothing.
  on_macos do
    on_arm do
      url "@url@/mysql-mcp-server-@version@-macos-arm64.tar.gz"
      sha256 "@sha256.macos-arm64@"
    end
    on_intel do
      url "@url@/mysql-mcp-server-@version@-macos-x64.tar.gz"
      sha256 "@sha256.macos-x64@"
    end
  end

  on_linux do
    on_arm do
      url "@url@/mysql-mcp-server-@version@-linux-arm64.tar.gz"
      sha256 "@sha256.linux-arm64@"
    end
    on_intel do
      url "@url@/mysql-mcp-server-@version@-linux-x64.tar.gz"
      sha256 "@sha256.linux-x64@"
    end
  end

  def install
    libexec.install Dir["*"]
    # Editors run this launcher by its path in Homebrew's bin folder, which stays the same across upgrades.
    # MYSQL_MCP_LAUNCHER tells the setup page to write that path into them.
    (bin/"mysql-mcp-server").write_env_script libexec/"bin/mysql-mcp-server",
      MYSQL_MCP_LAUNCHER: "#{HOMEBREW_PREFIX}/bin/mysql-mcp-server"
  end

  def caveats
    <<~EOS
      Open the setup page to add a connection and add the server to your editors:
        mysql-mcp-server --ui
    EOS
  end

  test do
    assert_equal "mysql-mcp-server #{version}", shell_output("#{bin}/mysql-mcp-server --version").strip
  end
end
