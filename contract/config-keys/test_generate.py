"""Regression checks for the inventory's published-core inheritance boundary."""
import importlib.util
from pathlib import Path
import sys
import unittest

SPEC = importlib.util.spec_from_file_location("config_inventory", Path(__file__).with_name("generate.py"))
g = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = g
SPEC.loader.exec_module(g)


class InheritanceTests(unittest.TestCase):
    def keys(self, core, emulator):
        types = g.parse_file(core, "core/CoreConfig.java")
        types += g.parse_file(emulator, "emulator/EmulatorConfig.java")
        model = g.Model(types)
        root = next(t for t in types if t.config_prefix is not None)
        keys = []
        model.walk(root, "", keys)
        return keys

    def test_covariant_groups_keep_inherited_keys_and_apply_override_defaults_once(self):
        keys = self.keys('''
            interface CoreConfig { int port(); CoreStorage storage(); }
            interface CoreStorage {
                @WithDefault("memory") String mode();
                @WithDefault("PT5S") Duration flushInterval();
            }
        ''', '''
            @ConfigMapping(prefix="floci-test")
            interface EmulatorConfig extends CoreConfig {
                @WithDefault("4599") int port();
                Storage storage();
                interface Storage extends CoreStorage {
                    @WithDefault("wal") String mode();
                    Optional<String> hostPath();
                }
            }
        ''')
        self.assertEqual(4, len(keys))
        by_name = {k.name: k for k in keys}
        self.assertEqual(len(keys), len(by_name))
        self.assertEqual("4599", by_name["port"].default)
        self.assertEqual("wal", by_name["storage.mode"].default)
        self.assertEqual("PT5S", by_name["storage.flush-interval"].default)
        self.assertEqual("core/CoreConfig.java", by_name["storage.flush-interval"].file)
        self.assertEqual("emulator/EmulatorConfig.java", by_name["storage.mode"].file)

    def test_missing_inherited_source_cannot_silently_drop_shared_keys(self):
        with self.assertRaisesRegex(ValueError, "unresolved inherited interface MissingCore"):
            self.keys("", '@ConfigMapping(prefix="x") interface Root extends MissingCore { int port(); }')

    def test_diamond_inheritance_does_not_duplicate_properties(self):
        keys = self.keys('''
            interface Base { @WithDefault("5") int timeout(); }
            interface Left extends Base {}
            interface Right extends Base {}
        ''', '@ConfigMapping(prefix="x") interface Root extends Left, Right {}')
        self.assertEqual(["timeout"], [k.name for k in keys])


class AliasTests(unittest.TestCase):
    def test_shared_and_emulator_aliases_include_conversion_and_wildcard(self):
        class Source:
            def __init__(self, files):
                self.files = files
            def show(self, path):
                return self.files[path]
        core = Source({"runtime/src/main/java/io/floci/core/config/LegacyKey.java":
                       'new LegacyKey("services.docker-network", "docker.network", Conversion.NONE)'})
        emulator = Source({
            "src/main/resources/META-INF/services/io.floci.core.identity.EmulatorIdentity": "# provider\ntest.Identity\n",
            "src/main/java/test/Identity.java": 'new LegacyKey("storage.services.*.flush-interval-ms",\n'
                                              '"storage.services.*.flush-interval", LegacyKey.Conversion.MILLIS_TO_DURATION)'
        })
        self.assertEqual([
            ("services.docker-network", "docker.network", "NONE"),
            ("storage.services.*.flush-interval-ms", "storage.services.*.flush-interval", "MILLIS_TO_DURATION")
        ], g.legacy_aliases(emulator, core))


if __name__ == "__main__":
    unittest.main()
