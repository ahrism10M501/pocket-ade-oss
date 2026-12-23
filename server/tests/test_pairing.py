"""Device keys: forced command, tunnels only to the PC's own localhost, and one key per device."""
from pathlib import Path
import tempfile
import unittest

from server.pocket_ade import authorize, device_files, revoke


class PairingTests(unittest.TestCase):
    def test_key_is_added_once_and_old_entries_gain_localhost_tunnels(self):
        with tempfile.TemporaryDirectory() as tmp:
            ssh = Path(tmp) / ".ssh"
            public = "ssh-ed25519 AAAAphone pocket-ade-phone"
            ssh.mkdir()
            (ssh / "authorized_keys").write_text('ssh-ed25519 AAAAother me\nrestrict,command="old" ' + public + "\n")
            authorize(ssh, public, 'python3 "x".py bridge')
            authorize(ssh, public, 'python3 "x".py bridge')
            lines = (ssh / "authorized_keys").read_text().splitlines()
            self.assertEqual(lines[0], "ssh-ed25519 AAAAother me")
            # An existing entry keeps its own bridge command; only the options change.
            self.assertEqual(lines[1], 'restrict,port-forwarding,permitopen="localhost:*",command="old" ' + public)
            self.assertEqual(len(lines), 2)
            authorize(ssh, "ssh-ed25519 AAAAnew pocket-ade-phone", 'python3 "x".py bridge')
            self.assertEqual((ssh / "authorized_keys").read_text().splitlines()[2],
                             'restrict,port-forwarding,permitopen="localhost:*",command="python3 \\"x\\".py bridge" ssh-ed25519 AAAAnew pocket-ade-phone')
            self.assertEqual((ssh / "authorized_keys").stat().st_mode & 0o777, 0o600)

    def test_each_device_has_its_own_files_and_revokes_alone(self):
        with tempfile.TemporaryDirectory() as tmp:
            state, ssh = Path(tmp) / "state", Path(tmp) / ".ssh"
            state.mkdir(); ssh.mkdir()
            self.assertEqual(device_files(state, "phone"), (state / "phone_ed25519", state / "phone-pairing.json"))
            for device, blob in [("phone", "AAAAphone"), ("laptop", "AAAAlaptop")]:
                identity, pairing = device_files(state, device)
                identity.write_text("private"); pairing.write_text("{}")
                identity.with_suffix(".pub").write_text(f"ssh-ed25519 {blob} pocket-ade-{device}")
                authorize(ssh, f"ssh-ed25519 {blob} pocket-ade-{device}", "bridge")
            revoke(state, "laptop", ssh)
            keys = (ssh / "authorized_keys").read_text()
            self.assertIn("AAAAphone", keys)
            self.assertNotIn("AAAAlaptop", keys)
            self.assertFalse((state / "laptop_ed25519").exists() or (state / "laptop-pairing.json").exists())
            self.assertTrue((state / "phone_ed25519").exists())

    def test_device_names_cannot_leave_the_state_folder(self):
        for name in ["../x", "Laptop", "", "a/b", "-x"]:
            with self.assertRaises(SystemExit):
                device_files(Path("/tmp/state"), name)


if __name__ == "__main__":
    unittest.main()
