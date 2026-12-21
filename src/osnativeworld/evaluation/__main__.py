"""Count canonical user-emulator activations offline, without a runner."""
import argparse
import json
from pathlib import Path

from .user_activations import count_user_activations


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence', required=True, type=Path)
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    bundle = json.loads(args.evidence.read_text())
    result = count_user_activations(bundle)
    content = json.dumps({'user_activations': result, 'pending_reviews': [], 'api_requests': 0},
                         ensure_ascii=False, indent=2) + '\n'
    args.output.parent.mkdir(parents=True, exist_ok=True)
    if args.output.exists() and args.output.read_text() != content:
        raise ValueError('Use a new output path for different evidence')
    args.output.write_text(content)


if __name__ == '__main__':
    main()
