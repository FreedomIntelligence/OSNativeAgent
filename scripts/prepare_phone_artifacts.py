#!/usr/bin/env python3
"""Build missing local APKs without touching a device or model."""
from osnative_apps import prepare_phone

if __name__ == '__main__':
    count = prepare_phone()
    print(f'Phone artifacts ready: {count} local APKs plus two system-image Apps')
