#!/bin/sh
# Renders the PNG icons from the SVGs with resvg (https://github.com/linebender/resvg;
# `brew install resvg` or `cargo install resvg`). Run from web/: icon-src/render.sh
# resvg warns that it skips favicon.svg's dark-mode rule: favicon-32.png is the light version, as intended.
set -e
render() { # svg size out
  resvg -w "$2" -h "$2" "$1" "$3"
}
render public/favicon.svg 32 public/favicon-32.png
render icon-src/any.svg 192 public/icon-192.png
render icon-src/any.svg 512 public/icon-512.png
render icon-src/maskable.svg 512 public/icon-maskable-512.png
render icon-src/square.svg 180 public/apple-touch-icon.png
render icon-src/named-any.svg 192 public/icon-named-192.png
render icon-src/named-any.svg 512 public/icon-named-512.png
render icon-src/named-maskable.svg 512 public/icon-named-maskable-512.png
render icon-src/named-square.svg 180 public/apple-touch-icon-named.png
render icon-src/badge.svg 96 public/badge-96.png
# public/no-icon-96.png is not rendered: 96 by 96 transparent pixels (sw.js says what for).
