#!/bin/sh
# Writes the apt repository that users add once to get mysql-mcp-server, and its updates, with apt.
#   src/bundle/deb/apt-repo.sh <folder with the .deb files> <output folder> <signing key id>
# The key must be in gpg's keyring (GNUPGHOME). The output holds the packages, the signed index
# (dists/stable) and the public key users install, mysql-mcp-server.gpg. Only the packages given are in
# it: the repository always offers the latest release, and a rebuild replaces the old one.
set -eu

debs="$(cd "$1" && pwd)"
mkdir -p "$2"
out="$(cd "$2" && pwd)"
key="$3"

mkdir -p "$out/pool/main"
cp "$debs"/*.deb "$out/pool/main/"
cd "$out"
for arch in amd64 arm64; do
  mkdir -p "dists/stable/main/binary-$arch"
  apt-ftparchive --arch "$arch" packages pool/main > "dists/stable/main/binary-$arch/Packages"
  grep -q '^Package: mysql-mcp-server$' "dists/stable/main/binary-$arch/Packages"
  gzip -9nk "dists/stable/main/binary-$arch/Packages"
done

apt-ftparchive \
  -o APT::FTPArchive::Release::Origin=mysql-mcp-server \
  -o APT::FTPArchive::Release::Label=mysql-mcp-server \
  -o APT::FTPArchive::Release::Suite=stable \
  -o APT::FTPArchive::Release::Codename=stable \
  -o APT::FTPArchive::Release::Architectures="amd64 arm64" \
  -o APT::FTPArchive::Release::Components=main \
  -o APT::FTPArchive::Release::Description="mysql-mcp-server, from https://github.com/culinablaz/mysql-mcp-server" \
  release dists/stable > Release.tmp
mv Release.tmp dists/stable/Release

gpg --batch --yes --local-user "$key" --clearsign -o dists/stable/InRelease dists/stable/Release
gpg --batch --yes --local-user "$key" --armor --detach-sign -o dists/stable/Release.gpg dists/stable/Release
gpg --batch --yes --export "$key" > mysql-mcp-server.gpg
[ -s mysql-mcp-server.gpg ]
