"""Shared phone sizing for newly created benchmark AVDs."""
from pathlib import Path
import re

IMAGE_PACKAGE = 'system-images;android-37.0;google_apis;x86_64'
DEVICE_PROFILE = 'pixel_6'
PHONE_DEFAULTS = {'hw.ramSize': '3072', 'hw.cpu.ncore': '4',
                  'disk.dataPartition.size': '32G', 'hw.lcd.width': '1080',
                  'hw.lcd.height': '2400', 'hw.lcd.density': '420'}
# Screen geometry fixes GUI coordinates and screenshots across runs. RAM and
# cores are host-capacity choices: start_emulator.sh passes them at boot
# (OSNATIVE_PHONE_MEMORY_MB / OSNATIVE_PHONE_CORES), so they are not checked.
FIXED_KEYS = ('hw.lcd.width', 'hw.lcd.height', 'hw.lcd.density')


def read_config(path):
    return {key.strip(): value.strip() for line in Path(path).read_text().splitlines()
            if '=' in line for key, value in [line.split('=', 1)]}


def configure_new_avd(path):
    """Apply installer defaults before first boot; callers only pass new AVDs."""
    values = read_config(path)
    values.update(PHONE_DEFAULTS)
    Path(path).write_text(''.join(f'{key}={value}\n' for key, value in values.items()))


def validate_existing_avd(path, sdk):
    """Read only. A larger disk is fine; changing initialized data is not safe."""
    values = read_config(path)
    image = Path(values.get('image.sysdir.1', ''))
    image = image if image.is_absolute() else Path(sdk) / image
    expected = Path(sdk).joinpath(*IMAGE_PACKAGE.split(';'))
    if image.resolve() != expected.resolve():
        raise ValueError('AVD uses a different system image: ' + str(path))
    size = re.fullmatch(r'(\d+)([KMGT]?)(?:B)?', values.get('disk.dataPartition.size', '').upper())
    if size is None or int(size[1]) * 1024 ** {'': 0, 'K': 1, 'M': 2, 'G': 3, 'T': 4}[size[2]] < 32 * 1024 ** 3:
        raise ValueError('AVD data partition must be at least 32G; use a new AVD name: ' + str(path))
    if any(values.get(key) != PHONE_DEFAULTS[key] for key in FIXED_KEYS):
        raise ValueError('AVD screen differs from the benchmark phone; use a new AVD name: ' + str(path))


if __name__ == '__main__':
    import argparse
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('config', type=Path)
    configure_new_avd(parser.parse_args().config)
