"""HTTP transport shared by every provider, with one retry policy.

The policy is deliberately the same for every provider so a failure means the
same thing everywhere:

* 15 second timeout per attempt.
* A network error or a 5xx is retried after 2, then 5, then 10 seconds.
* A 429 is retried once after the server's ``Retry-After`` (capped) and the
  provider's minimum gap between requests is raised, so the next call is
  gentler instead of hammering the endpoint again.
* 401 and 404 are never retried: the session is gone or the path/id is wrong,
  and repeating the same request cannot change that.
"""
from __future__ import annotations

import asyncio
import time
from typing import Any

import httpx

from .base import MailProvider, ProviderError
from .common import USER_AGENT

# Seconds to wait before each retry of a transient failure.
RETRY_DELAYS: tuple[float, ...] = (2.0, 5.0, 10.0)
# A provider that answered 429 is throttled for at least this long between calls.
THROTTLE_GAP_SECONDS = 1.0
MAX_RETRY_AFTER_SECONDS = 30.0


def retry_after_seconds(response: httpx.Response) -> float | None:
    header = response.headers.get("retry-after")
    if not header:
        return None
    try:
        value = float(header)
    except ValueError:
        return None
    return value if value > 0 else None


class HttpMailProvider(MailProvider):
    base: str = ""
    timeout: float = 15.0
    # Tests inject an httpx.MockTransport here to exercise the real adapter code.
    transport: httpx.AsyncBaseTransport | None = None

    def __init__(self) -> None:
        self._min_gap = 0.0
        self._last_request_at = 0.0

    async def _throttle(self) -> None:
        if self._min_gap <= 0:
            return
        wait = self._min_gap - (time.monotonic() - self._last_request_at)
        if wait > 0:
            await asyncio.sleep(wait)

    def _slow_down(self, seconds: float) -> None:
        self._min_gap = max(self._min_gap, min(seconds, MAX_RETRY_AFTER_SECONDS))

    async def _request(
        self,
        method: str,
        url: str,
        *,
        headers: dict[str, str] | None = None,
        params: dict[str, Any] | None = None,
        json_body: Any = None,
        data: Any = None,
        timeout: float | None = None,
        retry: bool = True,
    ) -> httpx.Response:
        merged = {"Accept": "application/json", "User-Agent": USER_AGENT, **(headers or {})}
        attempt = 0
        while True:
            await self._throttle()
            self._last_request_at = time.monotonic()
            try:
                async with httpx.AsyncClient(
                    timeout=timeout or self.timeout, transport=self.transport
                ) as client:
                    response = await client.request(
                        method, url, headers=merged, params=params, json=json_body, data=data
                    )
            except httpx.HTTPError as exc:
                if not retry or attempt >= len(RETRY_DELAYS):
                    raise ProviderError(
                        f"{self.id} network error: {exc}",
                        provider=self.id,
                        retryable=True,
                    ) from exc
                await asyncio.sleep(RETRY_DELAYS[attempt])
                attempt += 1
                continue

            status = response.status_code
            if status < 400:
                # A successful call slowly relaxes the throttle back to zero.
                self._min_gap = max(0.0, self._min_gap * 0.5)
                return response

            if status == 429:
                wait = retry_after_seconds(response)
                self._slow_down(wait or THROTTLE_GAP_SECONDS)
                if retry and wait is not None and attempt == 0:
                    await asyncio.sleep(min(wait, MAX_RETRY_AFTER_SECONDS))
                    attempt += 1
                    continue
                raise self._error(response)

            if status >= 500 and retry and attempt < len(RETRY_DELAYS):
                await asyncio.sleep(RETRY_DELAYS[attempt])
                attempt += 1
                continue

            # 4xx (including 401 and 404) are final for this transport.
            raise self._error(response)

    def _url(self, path: str) -> str:
        return f"{self.base.rstrip('/')}/{path.lstrip('/')}"

    def _error(self, response: httpx.Response) -> ProviderError:
        from .common import _error

        return _error(self.id, response)


# The old name is kept so existing imports and tests keep working.
HttpAdapter = HttpMailProvider
