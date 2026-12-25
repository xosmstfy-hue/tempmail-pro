"""Retry, timeout and error semantics shared by every provider.

Each test drives the real adapter code through an ``httpx.MockTransport`` so the
404 / 429 / offline paths are exercised without touching the network.
"""
import asyncio
import unittest
from unittest import mock

import httpx

from platform.server.multi import engine
from platform.server.multi.providers import (
    GuerrillaAdapter,
    LinshiAdapter,
    MailTmAdapter,
    TempFastMailAdapter,
    TempMailPlusAdapter,
    TempmEmailAdapter,
)
from platform.server.multi.providers.base import ProviderError
from platform.server.multi.providers.http import RETRY_DELAYS

KEYLESS = [
    TempmEmailAdapter,
    TempFastMailAdapter,
    LinshiAdapter,
    MailTmAdapter,
    TempMailPlusAdapter,
    GuerrillaAdapter,
]


def run(coro):
    return asyncio.run(coro)


class PolicyTest(unittest.TestCase):
    def setUp(self):
        self.sleeps = []
        self._patch = mock.patch(
            "platform.server.multi.providers.http.asyncio.sleep",
            new=self._sleep,
        )
        self._patch.start()

    def tearDown(self):
        self._patch.stop()

    async def _sleep(self, seconds):
        self.sleeps.append(seconds)

    def adapter(self, cls, handler):
        instance = cls()
        instance.transport = httpx.MockTransport(handler)
        return instance

    def test_404_is_final_and_not_retried_for_every_provider(self):
        for cls in KEYLESS:
            calls = []

            def handler(request, _calls=calls):
                _calls.append(request)
                return httpx.Response(404, json={"detail": "not found"})

            adapter = self.adapter(cls, handler)
            with self.assertRaises(ProviderError) as ctx:
                run(adapter._request("GET", adapter._url("/probe")))
            self.assertEqual(404, ctx.exception.status, cls.__name__)
            self.assertTrue(ctx.exception.permanent, cls.__name__)
            self.assertEqual(1, len(calls), f"{cls.__name__} retried a 404")
            self.assertEqual([], self.sleeps, f"{cls.__name__} slept on a 404")
            self.sleeps.clear()

    def test_429_honours_retry_after_then_backs_off_for_every_provider(self):
        for cls in KEYLESS:
            calls = []

            def handler(request, _calls=calls):
                _calls.append(request)
                return httpx.Response(429, headers={"Retry-After": "3"}, json={"detail": "slow down"})

            adapter = self.adapter(cls, handler)
            with self.assertRaises(ProviderError) as ctx:
                run(adapter._request("GET", adapter._url("/probe")))
            self.assertEqual(429, ctx.exception.status, cls.__name__)
            self.assertEqual(2, len(calls), f"{cls.__name__} did not retry the 429 once")
            self.assertIn(3.0, self.sleeps, f"{cls.__name__} ignored Retry-After")
            self.assertGreaterEqual(adapter._min_gap, 3.0, f"{cls.__name__} did not slow down")
            self.sleeps.clear()

    def test_network_failure_is_retried_after_2_5_10_seconds(self):
        for cls in KEYLESS:
            calls = []

            def handler(request, _calls=calls):
                _calls.append(request)
                raise httpx.ConnectError("offline", request=request)

            adapter = self.adapter(cls, handler)
            with self.assertRaises(ProviderError) as ctx:
                run(adapter._request("GET", adapter._url("/probe")))
            self.assertTrue(ctx.exception.retryable, cls.__name__)
            self.assertEqual(1 + len(RETRY_DELAYS), len(calls), f"{cls.__name__} attempt count")
            self.assertEqual(list(RETRY_DELAYS), self.sleeps, f"{cls.__name__} delays")
            self.assertEqual([2.0, 5.0, 10.0], self.sleeps)
            self.sleeps.clear()

    def test_5xx_is_retried_then_surfaces(self):
        for cls in KEYLESS:
            calls = []

            def handler(request, _calls=calls):
                _calls.append(request)
                return httpx.Response(503, json={"detail": "overloaded"})

            adapter = self.adapter(cls, handler)
            with self.assertRaises(ProviderError) as ctx:
                run(adapter._request("GET", adapter._url("/probe")))
            self.assertEqual(503, ctx.exception.status, cls.__name__)
            self.assertEqual(1 + len(RETRY_DELAYS), len(calls), cls.__name__)
            self.assertEqual([2.0, 5.0, 10.0], self.sleeps)
            self.sleeps.clear()

    def test_401_is_never_retried(self):
        for cls in KEYLESS:
            calls = []

            def handler(request, _calls=calls):
                _calls.append(request)
                return httpx.Response(401, json={"detail": "expired"})

            adapter = self.adapter(cls, handler)
            with self.assertRaises(ProviderError) as ctx:
                run(adapter._request("GET", adapter._url("/probe")))
            self.assertEqual(401, ctx.exception.status)
            self.assertEqual(1, len(calls), f"{cls.__name__} retried a 401")
            self.sleeps.clear()


class RegistryTest(unittest.TestCase):
    def test_dead_mail_gw_is_gone(self):
        self.assertIsNone(engine.get_adapter("mail.gw"))
        self.assertNotIn("mail.gw", {item.id for item in engine.adapters()})

    def test_temp_mail_plus_uses_the_live_host(self):
        adapter = engine.get_adapter("temp-mail.plus")
        self.assertIsNotNone(adapter)
        self.assertEqual("https://tempmail.plus", adapter.base)
        self.assertFalse(adapter.requires_key)
        self.assertIn("rover.info", adapter.known_domains)

    def test_domain_routes_to_its_own_provider(self):
        mapping = engine.domain_provider_map()
        self.assertEqual("temp-mail.plus", mapping.get("rover.info"))
        self.assertEqual("linshi", mapping.get("linshi.xyz"))
        self.assertEqual("tempm.email", mapping.get("tempm.email"))
        first = engine._matching_adapters("someone@rover.info", None)[0]
        self.assertEqual("temp-mail.plus", first.id)
        first = engine._matching_adapters("someone@linshi.xyz", None)[0]
        self.assertEqual("linshi", first.id)

    def test_every_provider_has_its_own_module_and_base(self):
        modules = set()
        for adapter in engine.adapters():
            modules.add(type(adapter).__module__)
            if adapter.available:
                self.assertTrue(adapter.base, adapter.id)
        # Each concrete provider lives in its own module under providers/.
        self.assertGreaterEqual(len(modules), 10)


class TempMailPlusParsingTest(unittest.TestCase):
    def _adapter(self, handler):
        adapter = TempMailPlusAdapter()
        adapter.transport = httpx.MockTransport(handler)
        return adapter

    def test_inbox_and_detail_map_to_the_common_shape(self):
        def handler(request):
            if request.url.path == "/api/mails":
                return httpx.Response(
                    200,
                    json={
                        "result": True,
                        "count": 1,
                        "mail_list": [
                            {
                                "mail_id": 42,
                                "from_mail": "sender@example.com",
                                "from_name": "Sender",
                                "subject": "Your code",
                                "timestamp": 1766700000,
                                "is_new": True,
                                "attachment_count": 0,
                            }
                        ],
                    },
                )
            return httpx.Response(
                200,
                json={
                    "result": True,
                    "from": "Sender <sender@example.com>",
                    "from_mail": "sender@example.com",
                    "subject": "Your code",
                    "html": "<p>Your verification code is <b>482913</b></p>",
                    "timestamp": 1766700000,
                },
            )

        adapter = self._adapter(handler)
        messages = run(adapter.inbox(None, "user@rover.info"))
        self.assertEqual(1, len(messages))
        self.assertEqual("42", messages[0].id)
        self.assertEqual("sender@example.com", messages[0].sender_address)
        self.assertTrue(messages[0].seen is False)
        detail = run(adapter.message(None, "user@rover.info", "42"))
        self.assertIn("482913", detail.text)
        self.assertEqual("482913", detail.detail()["otp"])

    def test_rejected_detail_is_a_404(self):
        adapter = self._adapter(lambda request: httpx.Response(200, json={"result": False}))
        with self.assertRaises(ProviderError) as ctx:
            run(adapter.message(None, "user@rover.info", "9"))
        self.assertEqual(404, ctx.exception.status)
        self.assertTrue(ctx.exception.permanent)


if __name__ == "__main__":
    unittest.main()
