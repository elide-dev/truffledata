"""Check the release gate for native archives, shared libraries and ABI bindings."""
import unittest
from unittest.mock import Mock, patch

import io
import zipfile
from pathlib import Path

from check_natives import (abi_fingerprints, abi_source, ABI_CLASS, ARROW_EXPORTS, BINDINGS, Checker,
                           CSV_EXPORTS, FINGERPRINT, GRPC_EXPORTS, MACOS_MIN, NATIVE_MODULES, TOML_EXPORTS,
                           YAML_EXPORTS)


def listing(symbols):
    return ''.join('0000000000000000 T _%s\n' % symbol for symbol in symbols)


class ExportsTest(unittest.TestCase):
    def check(self, module, symbols):
        checker = Checker('/nonexistent')
        with patch.object(Checker, 'tool', return_value=listing(symbols)):
            checker.exports('archive.a', module, 'archive.a', ['--extern-only'])
        return checker.errors

    def test_yaml_requires_the_seam(self):
        self.assertEqual(self.check('yaml', YAML_EXPORTS | {'_ZN4c4yml4TreeC1Ev'}), [])
        errors = self.check('yaml', YAML_EXPORTS - {'td_yaml_stream_next'})
        self.assertEqual(len(errors), 1)
        self.assertIn('td_yaml_stream_next', errors[0])
        self.assertTrue(any('td_yaml_fingerprint' in e for e in self.check('yaml', YAML_EXPORTS - {'td_yaml_fingerprint'})))

    def test_toml_requires_the_seam(self):
        self.assertEqual(self.check('toml', TOML_EXPORTS), [])
        for symbol in TOML_EXPORTS:
            self.assertTrue(any(symbol in e for e in self.check('toml', TOML_EXPORTS - {symbol})))

    def test_grpc_requires_both_directions(self):
        self.assertEqual(self.check('grpc', GRPC_EXPORTS), [])
        for symbol in GRPC_EXPORTS:
            self.assertTrue(any(symbol in e for e in self.check('grpc', GRPC_EXPORTS - {symbol})))

    def test_http_requires_version_and_index(self):
        symbols = {'td_http_abi_version', 'td_http_index_v1'}
        self.assertEqual(self.check('http', symbols), [])
        for symbol in symbols:
            self.assertTrue(any(symbol in e for e in self.check('http', symbols - {symbol})))

    def test_only_http_uses_a_direct_c_abi(self):
        self.assertIn('http', NATIVE_MODULES)
        self.assertEqual(set(NATIVE_MODULES) - {'http'}, set(BINDINGS))
        self.assertEqual(set(BINDINGS), set(FINGERPRINT))

    def test_arrow_requires_both_codec_directions(self):
        self.assertEqual(self.check('arrow', ARROW_EXPORTS), [])
        for symbol in ('td_arrow_fingerprint', 'td_arrow_decode', 'td_arrow_encode'):
            self.assertTrue(any(symbol in e for e in self.check('arrow', ARROW_EXPORTS - {symbol})))

    def test_csv_exports_are_exact(self):
        self.assertEqual(self.check('csv-native', CSV_EXPORTS), [])
        self.assertTrue(self.check('csv-native', CSV_EXPORTS | {'simdutf_internal'}))

    def test_json_needs_only_its_fingerprint(self):
        self.assertEqual(self.check('json', {'td_json_fingerprint', 'anything'}), [])


class MacosPmrTest(unittest.TestCase):
    getter = '__ZNSt3__13pmr20get_default_resourceEv'
    destructor = '__ZNSt3__13pmr15memory_resourceD2Ev'
    rtti = '__ZTINSt3__13pmr15memory_resourceE'

    def macho_symbol(self, weak):
        return ('Symbol {\n Name: %s (42)\n Type: Undef (0x0)\n Flags [\n%s ]\n}\n'
                % (self.getter, ' WeakRef (0x40)\n' if weak else ''))

    def check(self, output, symbols=''):
        checker = Checker('/nonexistent')
        def tool(name, *args):
            return symbols if name == 'llvm-readobj' else output
        with patch.object(Checker, 'tool', side_effect=tool):
            checker.macos_pmr_imports('native.a', 'native.a')
        return checker.errors

    def test_only_weak_function_getter_is_allowed(self):
        self.assertEqual(self.check('%s w 0 0\n' % self.getter), [])
        for kind in ('U', 'v'):
            errors = self.check('%s %s 0 0\n' % (self.getter, kind))
            self.assertEqual(len(errors), 1)
            self.assertIn('system PMR import', errors[0])

    def test_macho_weak_flag_is_required_when_posix_nm_reports_u(self):
        output = 'native.a(api.o):\n%s U 0 0\n' % self.getter
        self.assertEqual(self.check(output, self.macho_symbol(True)), [])
        self.assertTrue(self.check(output, self.macho_symbol(False)))
        self.assertTrue(self.check(output, self.macho_symbol(True) + self.macho_symbol(False)))
        self.assertTrue(self.check(output, self.macho_symbol(True).replace(self.getter, self.rtti)))

    def test_destructors_rtti_vtables_and_other_functions_are_rejected(self):
        symbols = (self.destructor, self.rtti, '__ZTSNSt3__13pmr15memory_resourceE',
                   '__ZTVNSt3__13pmr15memory_resourceE', '__ZNSt3__13pmr19new_delete_resourceEv',
                   '__ZNKSt3__13pmr15memory_resource11do_is_equalERKS1_')
        for symbol in symbols:
            for kind in ('U', 'w', 'v'):
                with self.subTest(symbol=symbol, kind=kind):
                    self.assertEqual(len(self.check('%s %s\n' % (symbol, kind))), 1)

    def test_unrelated_libcxx_and_private_adapter_symbols_are_allowed(self):
        output = ('__ZNSt3__112length_errorD1Ev U 0 0\n'
                  '__ZN11truffledata6memory6detail23system_default_resourceEv w 0 0\n'
                  '__ZN11truffledata6memory12resource_refC1EPNSt3__13pmr15memory_resourceE U 0 0\n')
        self.assertEqual(self.check(output), [])

    def test_machine_and_bitcode_member_headers_and_symbol_normalization(self):
        output = ('native.a(api.o):\n%s w 0 0\n\nnative.a[typed.bc]:\n'
                  '_ZNSt3__13pmr20get_default_resourceEv w\napi.o:\n'
                  'typed.bc:\nnative.dylib:\nnative.a[more.o]: %s U 0 0\n'
                  % (self.getter, self.destructor))
        errors = self.check(output)
        self.assertEqual(len(errors), 1)
        self.assertIn(self.destructor, errors[0])

    def test_unrecognized_rows_are_not_silently_skipped(self):
        for row in ('unrecognized output', self.getter + ' ? 0 0', self.getter):
            self.assertIn('unrecognized llvm-nm undefined row', self.check(row)[0])

    def test_shared_audits_pmr_and_keeps_origin_allowlist(self):
        for kind, origin, weak in (('w', 'libc++', False), ('U', 'libc++', False),
                                   ('U', 'libc++', True), ('w', 'private', False),
                                   ('U', 'private', True)):
            checker = Checker('/nonexistent')

            def tool(name, *args):
                if name == 'llvm-readobj':
                    return self.macho_symbol(weak) if '--symbols' in args else 'FileType: DynamicLibrary\nCpuType: Arm64\n'
                if name == 'llvm-objdump':
                    if '--private-headers' in args:
                        return '      cmd LC_BUILD_VERSION\n    minos %s\n      sdk 26.0\n' % MACOS_MIN
                    return '@rpath/native.dylib\n' if '--dylib-id' in args else (
                        '@rpath/native.dylib (compatibility version 0.0.0)\n'
                        '/usr/lib/libc++.1.dylib (compatibility version 1.0.0)\n')
                if '--format=posix' in args:
                    return '%s %s 0 0\n' % (self.getter, kind)
                if '-m' in args:
                    return '(undefined) external %s (from %s)\n' % (self.getter, origin)
                return listing({'td_json_fingerprint'})

            with patch.object(Checker, 'tool', side_effect=tool):
                checker.macos_shared('native.dylib', 'json', 'shared')
            allowed = (kind == 'w' or weak) and origin == 'libc++'
            self.assertEqual(len(checker.errors), 0 if allowed else 1)
            if kind == 'U' and not weak:
                self.assertIn('system PMR import', checker.errors[0])
            if origin == 'private':
                self.assertIn('not bound to libSystem or libc++', checker.errors[0])

    def test_both_archive_kinds_audit_pmr_but_linux_is_unchanged(self):
        for expected in ('machine-code', 'bitcode'):
            for macos in (False, True):
                checker = Checker('/nonexistent')
                manifest = Mock(name='manifest', **{'read_text.return_value': ''})

                def tool(name, *args):
                    if name == 'llvm-objdump':
                        return '    cmd LC_BUILD_VERSION\n    minos %s\n' % MACOS_MIN
                    return '%s U\n' % self.getter if name == 'llvm-nm' else ''

                with patch.object(Checker, 'tool', side_effect=tool), patch('check_natives.subprocess.run'):
                    checker.archive(Path('native.a'), manifest, expected, 'archive', macos=macos)
                self.assertEqual(len(checker.errors), int(macos))
                if macos:
                    self.assertIn('system PMR import', checker.errors[0])

    def test_macho_archive_audits_all_getter_imports(self):
        for weak in (False, True):
            checker = Checker('/nonexistent')
            manifest = Mock(name='manifest', **{'read_text.return_value': ''})
            def tool(name, *args):
                if name == 'llvm-nm':
                    return 'native.a(api.o):\n%s U 0 0\n' % self.getter
                if name == 'llvm-objdump':
                    return '    cmd LC_BUILD_VERSION\n    minos %s\n' % MACOS_MIN
                return self.macho_symbol(weak) if name == 'llvm-readobj' else ''
            with patch.object(Checker, 'tool', side_effect=tool), patch('check_natives.subprocess.run'):
                checker.archive(Path('native.a'), manifest, 'machine-code', 'archive', macos=True)
            self.assertEqual(bool(checker.errors), not weak)


SIGNED, UNSIGNED = 'a' * 64, 'b' * 64


class MacosMinosTest(unittest.TestCase):
    def check(self, output):
        checker = Checker('/nonexistent')
        with patch.object(Checker, 'tool', return_value=output):
            checker.macos_minos('native.a', 'native.a')
        return checker.errors

    def test_every_member_must_be_at_or_below_the_floor(self):
        major = int(MACOS_MIN.split('.')[0])
        at, below, above = MACOS_MIN, '%d.0' % (major - 1), '%d.3' % major
        self.assertEqual(self.check('    cmd LC_BUILD_VERSION\n    minos %s\n    ntools 1\n    tool lld\n    version 23.1.6\n' % at), [])
        # Legacy LC_VERSION_MIN_MACOSX rows read "version"; one newer member among several still fails.
        self.assertEqual(self.check('    cmd LC_VERSION_MIN_MACOSX\n  version %s\n    cmd LC_BUILD_VERSION\n    minos %s\n' % (below, at)), [])
        errors = self.check('native.a(a.o):\nMach header\n    cmd LC_BUILD_VERSION\n    minos %s\nnative.a(b.o):\nMach header\n    cmd LC_BUILD_VERSION\n    minos %s\n' % (at, above))
        self.assertEqual(len(errors), 1)
        self.assertIn(above, errors[0])

    def test_missing_deployment_target_fails(self):
        self.assertIn('no LC_BUILD_VERSION', self.check('      sdk 26.0\n')[0])


ABI_SOURCE = ('public final class JsonAbi {\n  public static final String LP64_LITTLE = "%s";\n'
              '  public static final String LP64_LITTLE_AAPCS64 = "%s";\n}\n')


class AbiClassTest(unittest.TestCase):
    """The bindings' generated <Class>Abi must hold exactly one fingerprint per Myna 0.14.0 ABI class."""

    def test_each_class_has_its_fingerprint(self):
        found = abi_fingerprints(ABI_SOURCE % (SIGNED, UNSIGNED), b'\x00' + SIGNED.encode() + b'\x00' + UNSIGNED.encode())
        self.assertEqual(found, {'LP64_LITTLE': SIGNED, 'LP64_LITTLE_AAPCS64': UNSIGNED})
        self.assertEqual(found[ABI_CLASS['linux-aarch64']], UNSIGNED)
        self.assertEqual(found[ABI_CLASS['linux-aarch64-musl']], UNSIGNED)
        for classifier in ('linux-x86_64', 'linux-x86_64-musl', 'macos-aarch64'):
            self.assertEqual(found[ABI_CLASS[classifier]], SIGNED)

    def test_source_entry_is_found_by_its_build_path(self):
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, 'w') as sources:
            sources.writestr('protobuf-buffa/native/generated/BuffaAbi.java', ABI_SOURCE % (SIGNED, UNSIGNED))
            sources.writestr('protobuf-buffa/native/generated/Buffa.java', 'class Buffa {}')
        with zipfile.ZipFile(io.BytesIO(buffer.getvalue())) as sources:
            self.assertEqual(abi_source(sources, 'dev/elide/truffledata/buffa/generated/BuffaAbi'), ABI_SOURCE % (SIGNED, UNSIGNED))
            self.assertIsNone(abi_source(sources, 'dev/elide/truffledata/json/generated/JsonAbi'))

    def test_inconsistent_bindings_are_rejected(self):
        # A class missing from the sources, the classes sharing one fingerprint, or the compiled class holding others.
        self.assertIsNone(abi_fingerprints('public static final String LP64_LITTLE = "%s";' % SIGNED, SIGNED.encode()))
        self.assertIsNone(abi_fingerprints(ABI_SOURCE % (SIGNED, SIGNED), SIGNED.encode()))
        self.assertIsNone(abi_fingerprints(ABI_SOURCE % (SIGNED, UNSIGNED), SIGNED.encode()))
        self.assertIsNone(abi_fingerprints(ABI_SOURCE % (SIGNED, UNSIGNED), (SIGNED + ' ' + UNSIGNED + ' ' + 'c' * 64).encode()))


if __name__ == '__main__':
    unittest.main()
