#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RES_DIR="$(cd "${SCRIPT_DIR}/../res" && pwd)"

D2_BIN="${D2_BIN:-$(command -v d2 || echo "${HOME}/.local/bin/d2")}"
if [[ ! -x "${D2_BIN}" ]]; then
    echo "Error: d2 CLI not found. Install from https://d2lang.com/ or set D2_BIN." >&2
    exit 1
fi

D2_LIGHT_THEME="${D2_LIGHT_THEME:-0}"
D2_DARK_THEME="${D2_DARK_THEME:-200}"
D2_PAD="${D2_PAD:-24}"
D2_SCALE="${D2_SCALE:-0.7}"

for src in "${SCRIPT_DIR}"/*.d2; do
    name="$(basename "${src}" .d2)"
    "${D2_BIN}" \
        --theme "${D2_LIGHT_THEME}" \
        --dark-theme "${D2_DARK_THEME}" \
        --pad "${D2_PAD}" \
        --scale "${D2_SCALE}" \
        "${src}" "${RES_DIR}/${name}.svg"
    echo "Rendered ${RES_DIR}/${name}.svg"
done
