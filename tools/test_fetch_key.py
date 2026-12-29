import unittest

from fetch_key import build_login_payload, parse_trackers


class FetchKeyTest(unittest.TestCase):
    def test_build_login_payload_uses_android_short_code(self) -> None:
        payload = build_login_payload("user@example.com", "secret-pass", device_uuid="00000000-0000-4000-8000-000000000001")
        self.assertEqual(payload["auth"], {"email": "user@example.com", "password": "secret-pass"})
        self.assertEqual(payload["device"]["os"], "and")
        self.assertEqual(payload["device"]["uuid"], "00000000-0000-4000-8000-000000000001")
        self.assertEqual(payload["lang"], "en")

    def test_parse_trackers_skips_deleted_and_missing_secret(self) -> None:
        state = {
            "chipolos": [
                {
                    "id": 1,
                    "mac": "AA:BB:CC:DD:EE:FF",
                    "secret": "00112233445566778899AABBCCDDEEFF",
                    "hardware_version": "D10",
                    "fw_version": "15",
                    "data": {"name": "Keys"},
                },
                {
                    "id": 2,
                    "deleted": 1,
                    "secret": "ffffffffffffffffffffffffffffffff",
                },
                {
                    "id": 3,
                    "mac": "11:22:33:44:55:66",
                },
            ]
        }
        self.assertEqual(
            parse_trackers(state),
            [
                {
                    "id": 1,
                    "name": "Keys",
                    "mac": "AA:BB:CC:DD:EE:FF",
                    "hardware": "D10",
                    "firmware": "15",
                    "secret": "00112233445566778899aabbccddeeff",
                }
            ],
        )


if __name__ == "__main__":
    unittest.main()
