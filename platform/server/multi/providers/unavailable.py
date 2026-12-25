"""Provider adapter (split from the former monolithic adapters module)."""
from __future__ import annotations

import base64
import hashlib
import json
import re
import secrets
import urllib.parse
from datetime import datetime, timezone
from email.utils import parsedate_to_datetime
from typing import Any

import httpx

from ... import config, db
from .base import Account, Adapter, Domain, MailProvider, Message, ProviderError
from .common import USER_AGENT, _error, _html_text, _iso, _message_id, _sender
from .http import HttpAdapter, HttpMailProvider


class UnavailableAdapter(Adapter):
    available = False

    def __init__(
        self,
        *,
        id: str,
        name: str,
        docs: str,
        reason: str,
        priority: int = 200,
        requires_key: bool = False,
        key_label: str = "API key",
    ) -> None:
        self.id = id
        self.name = name
        self.docs = docs
        self.unavailable_reason = reason
        self.priority = priority
        self.requires_key = requires_key
        self.key_label = key_label

    async def health(self, secret: str | None) -> dict[str, Any]:
        raise ProviderError(self.unavailable_reason, provider=self.id, permanent=True, code="unavailable")

    async def create(self, secret, *, address=None, domain=None, local=None, password=None) -> Account:
        raise ProviderError(self.unavailable_reason, provider=self.id, permanent=True, code="unavailable")
