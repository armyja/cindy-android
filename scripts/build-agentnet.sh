#!/usr/bin/env bash
# Prerequisites: rustup toolchain install 1.96.0 --profile minimal --target aarch64-linux-android
#                sdkmanager 'ndk;28.2.13676358'
set -euo pipefail
unset LITE_KEYSTORE LITE_STORE_PASSWORD
root=$(cd "$(dirname "$0")/.." && pwd)
revision=993ca27bf86323327936e778c090e55b3abcb43b
rust=1.96.0
target=aarch64-linux-android
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
ndk="$sdk/ndk/28.2.13676358"
cache="$root/app/build/agentnet/$revision"
out="$root/app/build/generated/agentnet/jniLibs/arm64-v8a"
case "$(uname -s)" in
    Darwin) host=darwin-x86_64 ;;
    Linux) host=linux-x86_64 ;;
    *) echo "AgentNet requires a macOS or Linux Android NDK host." >&2; exit 1 ;;
esac
bin="$ndk/toolchains/llvm/prebuilt/$host/bin"
cc="$bin/aarch64-linux-android28-clang"
if [[ ! -x "$cc" ]]; then
    echo "Set ANDROID_HOME and install Android NDK 28.2.13676358." >&2
    exit 1
fi
if ! rustup target list --toolchain "$rust" --installed | grep -qx "$target"; then
    echo "Install Rust with: rustup toolchain install $rust --profile minimal --target $target" >&2
    exit 1
fi

# Only fetch the two libraries' manifests, locks, Rust modules and C API. No app
# sources or binaries. Validate cached and downloaded inputs on every invocation.
python3 - "$revision" "$root/scripts/agentnet-sources.sha256" "$cache" <<'PY'
from concurrent.futures import ThreadPoolExecutor
from hashlib import sha256
from pathlib import Path
from tempfile import NamedTemporaryFile
import subprocess
import sys

revision, manifest, cache = sys.argv[1:]
base = f"https://raw.githubusercontent.com/makecindy/cindy/{revision}/packages/"

def fetch(line):
    digest, name = line.split()
    path = Path(cache) / name
    if path.is_file() and sha256(path.read_bytes()).hexdigest() == digest:
        return
    data = subprocess.check_output(["curl", "-fsSL", "--proto", "=https", "--retry", "3",
                                    "--connect-timeout", "15", "--max-time", "90", base + name])
    if sha256(data).hexdigest() != digest:
        raise SystemExit(f"SHA-256 mismatch for {name}")
    path.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(dir=path.parent, delete=False) as temp:
        temp.write(data)
    Path(temp.name).replace(path)

with ThreadPoolExecutor(6) as pool:
    list(pool.map(fetch, Path(manifest).read_text().splitlines()))
PY

export CC_aarch64_linux_android="$cc"
export AR_aarch64_linux_android="$bin/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$cc"
export CARGO_TARGET_DIR="$cache/target"
# Keep local project and toolchain paths out of panic strings.
export CARGO_ENCODED_RUSTFLAGS="--remap-path-prefix=$cache=/agentnet"$'\x1f'"--remap-path-prefix=${CARGO_HOME:-$HOME/.cargo}=/cargo"
cargo +"$rust" build --release --locked --target "$target" --lib \
    --manifest-path "$cache/agent-net-native/Cargo.toml"

lib=liblite_agentnet.so
tmp=$(mktemp "$cache/$lib.XXXXXX")
trap 'rm -f "$tmp"' EXIT
"$cc" -std=c11 -O2 -fPIC -fvisibility=hidden -fstack-protector-strong -Wall -Wextra -Werror \
    -I"$cache/agent-net-native/include" -shared "$root/app/src/main/cpp/agentnet_jni.c" \
    "$CARGO_TARGET_DIR/$target/release/libcindy_agent_net_native.a" \
    -Wl,-soname,"$lib" -Wl,--exclude-libs,ALL -Wl,--gc-sections -Wl,--no-undefined \
    -Wl,-z,relro,-z,now,-z,noexecstack,-z,max-page-size=16384,-z,common-page-size=16384 \
    -llog -ldl -lm -o "$tmp"
"$bin/llvm-strip" --strip-unneeded "$tmp"
"$bin/llvm-readelf" -lW "$tmp" | awk '
    $1 == "LOAD" { count++; if ($NF != "0x4000") bad = 1 }
    END { if (!count || bad) { print "Unexpected ELF segment alignment" > "/dev/stderr"; exit 1 } }
'
mkdir -p "$out"
mv "$tmp" "$out/$lib"
echo "Built $lib for arm64-v8a with 16 KiB ELF alignment"
