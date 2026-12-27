import tempfile
import unittest
import zipfile
from pathlib import Path

import neoforge_server


class CommandClassesTest(unittest.TestCase):
    def jar(self, classes):
        path = Path(self.enterContext(tempfile.TemporaryDirectory())) / "mod.jar"
        with zipfile.ZipFile(path, "w") as archive:
            for name, data in classes.items():
                archive.writestr(name, data)
        return path

    def test_finds_server_and_client_command_listeners(self):
        jar = self.jar({
            "a/Plain.class": b"net/neoforged/neoforge/event/server/ServerStartedEvent",
            "a/Server.class": b"xx(Lnet/neoforged/neoforge/event/RegisterCommandsEvent;)V",
            "a/Client.class": b"xx(Lnet/neoforged/neoforge/client/event/RegisterClientCommandsEvent;)V",
            "a/notes.txt": b"net/neoforged/neoforge/event/RegisterCommandsEvent",
        })
        self.assertEqual(["a/Client.class", "a/Server.class"], neoforge_server.command_classes(jar))

    def test_a_jar_without_commands_is_clean(self):
        self.assertEqual([], neoforge_server.command_classes(self.jar({"a/Plain.class": b"xx"})))


class NeoVersionTest(unittest.TestCase):
    def test_reads_the_version_the_mod_is_built_for(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        (root / "gradle.properties").write_text("# neo_version=1\nneo_version = 21.1.250\n")
        self.assertEqual("21.1.250", neoforge_server.neo_version(root))


if __name__ == "__main__":
    unittest.main()
