# Written by the release workflow of culinablaz/safer-sql-mcp from src/bundle/homebrew/safer-sql-mcp.rb
# in that repository. Change it there: an edit made here is overwritten by the next release.
class SaferSqlMcp < Formula
  desc "MCP server that gives AI agents guarded access to MySQL and MariaDB"
  homepage "https://github.com/culinablaz/safer-sql-mcp"
  version "@version@"
  license "Apache-2.0"

  # Each bundle carries its own Java runtime, so the formula depends on nothing.
  on_macos do
    on_arm do
      url "@url@/safer-sql-mcp-@version@-macos-arm64.tar.gz"
      sha256 "@sha256.macos-arm64@"
    end
    on_intel do
      url "@url@/safer-sql-mcp-@version@-macos-x64.tar.gz"
      sha256 "@sha256.macos-x64@"
    end
  end

  on_linux do
    on_arm do
      url "@url@/safer-sql-mcp-@version@-linux-arm64.tar.gz"
      sha256 "@sha256.linux-arm64@"
    end
    on_intel do
      url "@url@/safer-sql-mcp-@version@-linux-x64.tar.gz"
      sha256 "@sha256.linux-x64@"
    end
  end

  def install
    libexec.install Dir["*"]
    # Editors run this launcher by its path in Homebrew's bin folder, which stays the same across upgrades.
    # SAFER_SQL_MCP_LAUNCHER tells the setup page to write that path into them.
    (bin/"safer-sql-mcp").write_env_script libexec/"bin/safer-sql-mcp",
      SAFER_SQL_MCP_LAUNCHER: "#{HOMEBREW_PREFIX}/bin/safer-sql-mcp"
    # The command's name before 0.8.0: editors set up with it keep working after `brew upgrade`.
    bin.install_symlink "safer-sql-mcp" => "mysql-mcp-server"
  end

  def caveats
    <<~EOS
      Open the setup page to add a connection and add the server to your editors:
        safer-sql-mcp
    EOS
  end

  test do
    assert_equal "safer-sql-mcp #{version}", shell_output("#{bin}/safer-sql-mcp --version").strip
    assert_equal "safer-sql-mcp #{version}", shell_output("#{bin}/mysql-mcp-server --version").strip
  end
end
