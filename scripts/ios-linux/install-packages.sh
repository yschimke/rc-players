#!/usr/bin/env bash
# Installs what prepare.sh, build.py and run.sh need on Ubuntu 24.04.
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
mapfile -t packages < "$here/packages.txt"
sudo apt-get update
sudo DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "${packages[@]}"

# One face for each script, as ios-lab's own image has: with the whole of fonts-noto-core, each search for a missing character would open
# hundreds of files.
faces=/usr/share/fonts/truetype/noto
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
(cd "$work" && apt-get download fonts-noto-core && dpkg -x fonts-noto-core_*.deb .)
for script in Bengali Devanagari Gujarati Gurmukhi Kannada Khmer Lao Malayalam Myanmar Oriya Sinhala Tamil Telugu Thai; do
  sudo install -D -m 644 "$work$faces/NotoSans$script-Regular.ttf" -t "$faces"
done
sudo install -D -m 644 "$work$faces/NotoSerifTibetan-Regular.ttf" -t "$faces"
