#!/usr/bin/env bash
set -euo pipefail

project_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
venv_path="${project_root}/.venv-mobileworld"
python_bin="${OSNATIVEWORLD_MOBILEWORLD_PYTHON:-/usr/bin/python3.12}"
uv_bin="${OSNATIVEWORLD_UV:-}"
if [[ -z "${uv_bin}" ]]; then
  uv_bin="$(command -v uv || true)"
fi

if [[ ! -x "${python_bin}" ]]; then
  echo "Python 3.12 is required at ${python_bin}" >&2
  exit 1
fi
if [[ -z "${uv_bin}" || ! -x "${uv_bin}" ]]; then
  echo "uv is required; set OSNATIVEWORLD_UV to its absolute path" >&2
  exit 1
fi
if [[ ! -f "${project_root}/relatedwork/MobileWorld/pyproject.toml" ]]; then
  echo "relatedwork/MobileWorld is missing" >&2
  exit 1
fi

"${uv_bin}" venv --clear --python "${python_bin}" "${venv_path}"
"${uv_bin}" pip install \
  --python "${venv_path}/bin/python" \
  --editable "${project_root}" \
  "Jinja2==3.1.6" \
  "loguru==0.7.3" \
  "openai==1.106.1" \
  "Pillow==12.3.0" \
  "pydantic==2.13.5"

# MobileWorld is imported directly from the audited related-work checkout.
# Installing the full framework would pull in its Docker server and evaluator
# stack. Its controller is also loaded directly; device prerequisites are
# installed separately by setup_mobileworld_device.py.
"${venv_path}/bin/python" -c \
  "from osnativeworld.benchmark.mobileworld_gui import load_mobileworld_modules; info, modules = load_mobileworld_modules(); print('MobileWorld GUI ready:', info.revision, modules.general_e2e.GeneralE2EAgentMCP.__name__)"

echo "Prepare the phone with: PYTHONPATH=src:scripts ${venv_path}/bin/python scripts/setup_mobileworld_device.py --serial DEVICE --adb /path/to/adb"
echo "Run with: ${venv_path}/bin/osnativeworld-mobileworld-gui --gui-policy mobileworld_general_e2e"
