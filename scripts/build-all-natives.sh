#!/usr/bin/env bash
set -euo pipefail

# Cross-compiles the Rust native core for macOS (ARM64 + x86_64), Linux (x86_64 + ARM64),
# and Windows (x86_64) directly from a single machine using rustup + cargo-zigbuild,
# then builds the universal NeoForge 1.21.1 JAR.
#
# Prerequisites on macOS:
#   brew install zig
#   cargo install cargo-zigbuild

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
RUST_DIR="${PROJECT_DIR}/rust-core"
NATIVES_DIR="${PROJECT_DIR}/src/main/resources/natives"

export PATH="$HOME/.cargo/bin:/opt/homebrew/bin:/usr/local/bin:$PATH"

if ! command -v rustup >/dev/null 2>&1; then
  echo "Error: rustup is required." >&2
  exit 1
fi

if ! command -v zig >/dev/null 2>&1 || ! command -v cargo-zigbuild >/dev/null 2>&1; then
  echo "Missing zig or cargo-zigbuild." >&2
  echo "Install them with:" >&2
  echo "  brew install zig" >&2
  echo "  cargo install cargo-zigbuild" >&2
  exit 1
fi

TARGETS=(
  "aarch64-apple-darwin:macos-aarch64:librustopt_native.dylib:cargo"
  "x86_64-apple-darwin:macos-x86_64:librustopt_native.dylib:cargo"
  "x86_64-unknown-linux-gnu:linux-x86_64:librustopt_native.so:zigbuild-glibc228"
  "aarch64-unknown-linux-gnu:linux-aarch64:librustopt_native.so:zigbuild-glibc228"
  "x86_64-pc-windows-gnu:windows-x86_64:rustopt_native.dll:zigbuild"
)

echo "==> Ensuring Rust targets are installed..."
for entry in "${TARGETS[@]}"; do
  IFS=':' read -r triple _ _ _ <<< "${entry}"
  rustup target add "${triple}"
done

echo "==> Running native Rust unit tests..."
(cd "${RUST_DIR}" && cargo test)

for entry in "${TARGETS[@]}"; do
  IFS=':' read -r triple platform lib_name mode <<< "${entry}"
  echo "==> Building ${platform} (${triple})..."

  case "${mode}" in
    cargo)
      (cd "${RUST_DIR}" && cargo build --release --target "${triple}")
      ;;
    zigbuild-glibc228)
      (cd "${RUST_DIR}" && cargo zigbuild --release --target "${triple}.2.28")
      ;;
    zigbuild)
      (cd "${RUST_DIR}" && cargo zigbuild --release --target "${triple}")
      ;;
  esac

  mkdir -p "${NATIVES_DIR}/${platform}"
  cp "${RUST_DIR}/target/${triple}/release/${lib_name}" "${NATIVES_DIR}/${platform}/${lib_name}"
done

echo "==> Bundled native binaries:"
find "${NATIVES_DIR}" -type f | sort

echo "==> Packaging universal NeoForge JAR..."
(cd "${PROJECT_DIR}" && ./gradlew build -PskipCargoBuild=true --no-daemon)

JAR_FILE="$(ls "${PROJECT_DIR}"/build/libs/rustopt-*.jar | head -n 1)"
echo "==> Done! Universal JAR: ${JAR_FILE}"
jar tf "${JAR_FILE}" | grep "^natives/" | sort
