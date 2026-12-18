#!/usr/bin/env python3
"""Portable verifier regressions using real host ELF files, not Android execution."""

from pathlib import Path
import json
import shutil
import subprocess
import tempfile
import unittest
import zipfile

from verify_native_debug_symbols import ABIS, LIBRARY, check_manifest, verify


class NativeSymbolTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        for tool in ("gcc", "objcopy", "readelf", "nm", "addr2line"):
            if shutil.which(tool) is None:
                raise RuntimeError("The host ELF tests require " + tool)
        cls.work = tempfile.TemporaryDirectory()
        cls.root = Path(cls.work.name)
        source = cls.root / "backtrace-native.cpp"
        source.write_text('extern "C" void Java_backtraceio_library_BacktraceDatabase_addAttribute() {\n'
                          '    volatile int value = 7; (void)value;\n}\n')
        full = cls.root / "full.so"
        subprocess.run(["gcc", "-O2", "-g", "-fPIC", "-shared", "-Wl,--build-id=sha1", str(source), "-o", str(full)], check=True)
        subprocess.run(["objcopy", "--only-keep-debug", str(full), str(cls.root / "full.dbg")], check=True)
        subprocess.run(["objcopy", "--strip-unneeded", str(full), str(cls.root / "runtime.so")], check=True)
        subprocess.run(["objcopy", "--strip-debug", str(full), str(cls.root / "names.sym")], check=True)
        source.write_text(source.read_text().replace("= 7", "= 8"))
        subprocess.run(["gcc", "-O2", "-g", "-fPIC", "-shared", "-Wl,--build-id=sha1", str(source), "-o", str(cls.root / "different.so")], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.work.cleanup()

    def archives(self, symbol="full.dbg", abi="x86_64", duplicate=False):
        aar, symbols = self.root / "test.aar", self.root / "symbols.zip"
        with zipfile.ZipFile(aar, "w") as archive:
            archive.write(self.root / "runtime.so", f"jni/{abi}/{LIBRARY}")
        with zipfile.ZipFile(symbols, "w") as archive:
            archive.write(self.root / symbol, f"{abi}/{LIBRARY}.dbg")
            if duplicate:
                archive.write(self.root / symbol, f"{abi}/{LIBRARY}.sym")
        return aar, symbols

    def check(self, archives, abis=None):
        return verify(*archives, abis or ["x86_64"], Path("readelf"), Path("nm"), Path("addr2line"))

    def test_exact_stripped_binary_and_separate_debug_file(self):
        result = self.check(self.archives())
        self.assertRegex(result["modules"][0]["probe_source"], r"^backtrace-native\.cpp:[1-9][0-9]*(?::[0-9]+)?$")
        self.assertNotIn(str(self.root), json.dumps(result))

    def receipt(self, archives):
        manifest = self.root / "manifest.json"
        manifest.write_text(json.dumps(self.check(archives)), encoding="utf-8")
        return manifest

    def test_digest_guard_accepts_exact_verified_inputs(self):
        archives = self.archives()
        check_manifest(*archives, self.receipt(archives), ["x86_64"])

    def test_digest_guard_rejects_aar_changed_after_verification(self):
        archives = self.archives()
        manifest = self.receipt(archives)
        with archives[0].open("ab") as stream:
            stream.write(b"changed")
        with self.assertRaisesRegex(ValueError, "AAR changed"):
            check_manifest(*archives, manifest, ["x86_64"])

    def test_digest_guard_rejects_symbols_changed_after_verification(self):
        archives = self.archives()
        manifest = self.receipt(archives)
        with archives[1].open("ab") as stream:
            stream.write(b"changed")
        with self.assertRaisesRegex(ValueError, "symbol ZIP changed"):
            check_manifest(*archives, manifest, ["x86_64"])

    def test_function_names_without_dwarf_are_rejected(self):
        with self.assertRaisesRegex(ValueError, "DWARF"):
            self.check(self.archives("names.sym"))

    def test_different_build_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "different build ID"):
            self.check(self.archives("different.so"))

    def test_wrong_abi_label_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "architecture"):
            self.check(self.archives(abi="arm64-v8a"), ["arm64-v8a"])

    def test_missing_published_abi_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "ABI set"):
            self.check(self.archives(), list(ABIS))

    def test_multiple_companions_are_rejected(self):
        with self.assertRaisesRegex(ValueError, "one SDK symbol companion"):
            self.check(self.archives(duplicate=True))


if __name__ == "__main__":
    unittest.main()
