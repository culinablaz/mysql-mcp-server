#!/bin/sh
# Builds the Debian packages (amd64 and arm64) from the Linux bundles, for apt on Debian and Ubuntu.
#   src/bundle/deb/build-debs.sh <version> <folder with the bundles> <output folder>
# The package unpacks the bundle into /usr/lib/mysql-mcp-server and puts a launcher in /usr/bin that
# editors run by that path, which stays the same when apt installs a newer version.
set -eu

version="$1"
bundles="$(cd "$2" && pwd)"
mkdir -p "$3"
out="$(cd "$3" && pwd)"
here="$(cd "$(dirname "$0")" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

for pair in x64:amd64 arm64:arm64; do
  bundle_arch="${pair%%:*}"
  deb_arch="${pair#*:}"
  root="$work/$deb_arch"
  mkdir -p "$root/DEBIAN" "$root/usr/lib/mysql-mcp-server" "$root/usr/bin" "$root/usr/share/doc/mysql-mcp-server"

  tar -xzf "$bundles/mysql-mcp-server-$version-linux-$bundle_arch.tar.gz" -C "$root/usr/lib/mysql-mcp-server" \
    --strip-components=1
  mv "$root/usr/lib/mysql-mcp-server/LICENSE" "$root/usr/share/doc/mysql-mcp-server/copyright"
  install -m 755 "$here/mysql-mcp-server" "$root/usr/bin/mysql-mcp-server"

  size="$(du -sk "$root/usr" | cut -f1)"
  sed -e "s/@version@/$version/" -e "s/@arch@/$deb_arch/" -e "s/@size@/$size/" "$here/control" \
    > "$root/DEBIAN/control"

  chmod -R u+rwX,go+rX,go-w "$root"
  dpkg-deb --build --root-owner-group -Zxz "$root" "$out/mysql-mcp-server_${version}_$deb_arch.deb"
done
