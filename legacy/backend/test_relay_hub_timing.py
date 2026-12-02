import unittest

import relay_hub

# CentralRelay.connection() in the Android app sets a 15 s read timeout on /device/poll.
ANDROID_POLL_READ_TIMEOUT = 15.0


class RelayTimingTest(unittest.TestCase):
    def test_held_poll_returns_before_android_read_timeout(self):
        self.assertLess(relay_hub.POLL_HOLD + 2.0, ANDROID_POLL_READ_TIMEOUT)

    def test_idle_device_stays_online_across_a_held_poll(self):
        # Hold, then the client's 1.5 s pause between polls, plus network slack.
        self.assertLess(relay_hub.POLL_HOLD + 1.5 + 5.0, relay_hub.ONLINE_TIMEOUT)


if __name__ == "__main__":
    unittest.main()
