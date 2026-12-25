"""Shared parsing helpers for the provider adapters."""
from __future__ import annotations

import hashlib
import re
from datetime import datetime, timezone
from email.utils import parsedate_to_datetime
from typing import Any

import httpx

from .base import ProviderError

USER_AGENT = "TempMailPro/2.0 (+https://github.com/write2mustaf-cpu/tempmail-pro)"


def _iso(value: Any) -> str:
    if not value:
        return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    if isinstance(value, (int, float)):
        seconds = value / 1000 if value > 10_000_000_000 else value
        try:
            return datetime.fromtimestamp(seconds, tz=timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        except (OverflowError, OSError, ValueError):
            return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    text = str(value).strip()
    try:
        parsed = datetime.fromisoformat(text.replace("Z", "+00:00"))
        if parsed.tzinfo is None:
            parsed = parsed.replace(tzinfo=timezone.utc)
        return parsed.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    except ValueError:
        try:
            parsed = parsedate_to_datetime(text)
            if parsed.tzinfo is None:
                parsed = parsed.replace(tzinfo=timezone.utc)
            return parsed.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        except (TypeError, ValueError, OverflowError):
            return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _html_text(html: str) -> str:
    text = re.sub(r"(?is)<(script|style).*?</\1>", " ", html or "")
    text = re.sub(r"(?s)<[^>]+>", " ", text)
    return re.sub(r"\s+", " ", text).strip()


def _sender(raw: str | dict[str, Any] | None) -> tuple[str, str]:
    if isinstance(raw, dict):
        return str(raw.get("name") or ""), str(raw.get("address") or raw.get("email") or "")
    value = str(raw or "").strip()
    match = re.match(r"^\s*\"?([^\"<]+)\"?\s*<([^>]+)>\s*$", value)
    if match:
        return match.group(1).strip(), match.group(2).strip()
    return "", value


def _message_id(*parts: Any) -> str:
    seed = "|".join(str(part or "") for part in parts)
    return hashlib.sha256(seed.encode("utf-8")).hexdigest()[:20]


def _error(provider: str, response: httpx.Response, *, permanent_codes: set[int] | None = None) -> ProviderError:
    status = response.status_code
    permanent_codes = permanent_codes or {400, 401, 403, 404, 422}
    try:
        payload = response.json()
    except ValueError:
        payload = response.text[:300]
    message = ""
    if isinstance(payload, dict):
        message = str(
            payload.get("message")
            or payload.get("error")
            or payload.get("detail")
            or payload.get("error_description")
            or payload
        )
    else:
        message = str(payload)
    retry_after = None
    header = response.headers.get("retry-after")
    if header:
        try:
            retry_after = float(header)
        except ValueError:
            retry_after = None
    return ProviderError(
        f"{provider} HTTP {status}: {message[:240]}",
        provider=provider,
        status=status,
        permanent=status in permanent_codes,
        retryable=status in {408, 425, 429} or status >= 500,
        retry_after=retry_after,
    )


_OTP_KEYWORDS = r"(?:verification|verify|code|otp|passcode|pin|confirm|رمز|كود|تحقق|تأكيد|подтвержд\w*|код)"


def extract_otp(text: str) -> str | None:
    """Return a verification code that sits next to a verification keyword."""
    cleaned = _html_text(text)
    match = re.search(
        rf"(?is){_OTP_KEYWORDS}.{{0,40}}?(?=[0-9A-Za-z]{{4,8}}\b)(?=[0-9A-Za-z]*\d)([0-9A-Za-z]{{4,8}})",
        cleaned,
    )
    if not match:
        match = re.search(
            rf"(?is)\b(?=[0-9A-Za-z]{{4,8}}\b)(?=[0-9A-Za-z]*\d)"
            rf"([0-9A-Za-z]{{4,8}})(?=.{{0,20}}?{_OTP_KEYWORDS})",
            cleaned,
        )
    if not match:
        return None
    candidate = match.group(1)
    return candidate if any(char.isdigit() for char in candidate) else None
