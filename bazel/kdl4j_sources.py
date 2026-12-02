#!/usr/bin/env python3
"""Relocate the pinned, patched parser so a consumer's kdl4j cannot replace it."""
import sys
from pathlib import Path
from zipfile import ZipFile, ZipInfo

PACKAGE = 'dev.elide.truffledata.kdl.internal.kdl4j'

with ZipFile(sys.argv[1], 'w') as output:
    for source in sorted(map(Path, sys.argv[2:])):
        relative = source.as_posix().split('/src/main/java/dev/kdl/', 1)[1]
        entry = ZipInfo(PACKAGE.replace('.', '/') + '/' + relative)
        output.writestr(entry, source.read_bytes().replace(b'dev.kdl.', PACKAGE.encode() + b'.')
                        .replace(b'package dev.kdl;', b'package ' + PACKAGE.encode() + b';'))
