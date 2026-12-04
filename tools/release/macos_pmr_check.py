#!/usr/bin/env python3
"""Audit built macOS native artifacts with the release gate's PMR import policy."""
import argparse
from pathlib import Path
import sys

from check_natives import Checker


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--llvm-bin', required=True)
    parser.add_argument('artifacts', nargs='+', type=Path)
    args = parser.parse_args()
    checker = Checker(args.llvm_bin)
    for path in args.artifacts:
        print('Auditing macOS PMR imports: %s' % path)
        try:
            checker.macos_pmr_imports(path, str(path))
        except (OSError, RuntimeError) as error:
            checker.fail(str(path), str(error))
    if checker.errors:
        for error in checker.errors:
            print(error, file=sys.stderr)
        return 1
    print('macOS PMR import check passed: %d artifacts' % len(args.artifacts))
    return 0


if __name__ == '__main__':
    sys.exit(main())
